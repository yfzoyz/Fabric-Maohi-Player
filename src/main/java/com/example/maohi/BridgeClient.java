package com.example.maohi;

import org.slf4j.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * CF Worker 桥客户端：出站 WSS 长连到 Worker（Durable Object），
 * 把客户端的 vless-ws 流多路复用到本地 sing-box 入站。
 * 给入站不通、出站挡 7844（Argo 隧道用不了）的主机用。
 *
 * 帧格式（与 Worker 约定）：[type:1][streamId:4 BE][payload]
 * type 1=open（payload=early data），2=data，3=close。
 */
final class BridgeClient {

    private final Logger logger;
    private final String bridgeUrl;
    private final String bridgeKey;
    private final int localPort;
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .build();
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    private volatile boolean running = true;
    private volatile WebSocket agentSocket;
    private final Object sendLock = new Object();
    private ScheduledExecutorService scheduler;

    BridgeClient(Logger logger, String bridgeUrl, String bridgeKey, int localPort) {
        this.logger = logger;
        this.bridgeUrl = bridgeUrl;
        this.bridgeKey = bridgeKey;
        this.localPort = localPort;
    }

    void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "Maohi-Bridge");
            t.setDaemon(true);
            return t;
        });
        scheduler.execute(this::connectLoop);
        scheduler.scheduleWithFixedDelay(() -> {
            WebSocket ws = agentSocket;
            if (ws != null && !ws.isOutputClosed()) {
                synchronized (sendLock) {
                    try { ws.sendText("ping", true).join(); } catch (Exception ignored) { }
                }
            }
        }, 30, 30, TimeUnit.SECONDS);
    }

    void stop() {
        running = false;
        WebSocket ws = agentSocket;
        if (ws != null) ws.sendClose(WebSocket.NORMAL_CLOSURE, "stop");
        streams.values().forEach(Stream::closeLocal);
        streams.clear();
        if (scheduler != null) scheduler.shutdownNow();
    }

    private void connectLoop() {
        long backoffMs = 3000;
        while (running) {
            try {
                WebSocket ws = http.newWebSocketBuilder()
                    .header("Authorization", "Bearer " + bridgeKey)
                    .connectTimeout(Duration.ofSeconds(20))
                    .buildAsync(URI.create(bridgeUrl), new AgentListener())
                    .get(30, TimeUnit.SECONDS);
                agentSocket = ws;
                logger.info("[Maohi] Worker 桥已连接");
                backoffMs = 3000;
                // 等连接断开（AgentListener.onClose 计数）
                synchronized (this) {
                    while (running && agentSocket == ws && !ws.isInputClosed()) {
                        wait(5000);
                    }
                }
            } catch (Exception e) {
                if (running) {
                    logger.warn("[Maohi] Worker 桥连接失败，{} 秒后重试: {}",
                        backoffMs / 1000, e.toString());
                }
            }
            agentSocket = null;
            streams.values().forEach(Stream::closeLocal);
            streams.clear();
            if (!running) break;
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException e) {
                break;
            }
            backoffMs = Math.min(backoffMs * 2, 60000);
        }
    }

    // 待发帧队列：合并小帧再发（逐帧等发送完成只有 ~1Mbps）
    private final java.util.concurrent.BlockingQueue<byte[]> outQueue =
        new java.util.concurrent.LinkedBlockingQueue<>(4096);
    private volatile boolean senderStarted;

    private void sendFrame(int type, int id, byte[] payload) {
        ByteBuffer buf = ByteBuffer.allocate(5 + payload.length);
        buf.put((byte) type).putInt(id).put(payload);
        if (!outQueue.offer(buf.array())) {
            // 队列满说明对端跟不上，丢弃关闭帧以外的帧会破坏流，直接断开重连
            WebSocket ws = agentSocket;
            if (ws != null) ws.abort();
            return;
        }
        if (!senderStarted) {
            synchronized (this) {
                if (!senderStarted) {
                    senderStarted = true;
                    Thread t = new Thread(this::senderLoop, "Maohi-Bridge-Send");
                    t.setDaemon(true);
                    t.start();
                }
            }
        }
    }

    private void senderLoop() {
        java.util.List<byte[]> batch = new java.util.ArrayList<>();
        while (running) {
            try {
                byte[] first = outQueue.poll(1, TimeUnit.SECONDS);
                if (first == null) continue;
                batch.clear();
                batch.add(first);
                int total = first.length;
                long deadline = System.nanoTime() + 8_000_000L;
                while (total < 262144 && System.nanoTime() < deadline) {
                    byte[] next = outQueue.poll(1, TimeUnit.MILLISECONDS);
                    if (next == null) break;
                    batch.add(next);
                    total += next.length;
                }
                WebSocket ws = agentSocket;
                if (ws == null || ws.isOutputClosed()) continue;
                // 一批帧拼成一条 WS 消息，Worker 按长度前缀拆分
                ByteBuffer buf = ByteBuffer.allocate(4 * batch.size() + total);
                for (byte[] frame : batch) {
                    buf.putInt(frame.length).put(frame);
                }
                buf.flip();
                synchronized (sendLock) {
                    try { ws.sendBinary(buf, true).join(); }
                    catch (Exception ignored) { }
                }
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private final class AgentListener implements WebSocket.Listener {
        private ByteBuffer partial;

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(Long.MAX_VALUE);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data,
                                         boolean last) {
            if (partial == null) {
                partial = ByteBuffer.allocate(Math.max(data.remaining(), 8192));
            }
            if (partial.remaining() < data.remaining()) {
                ByteBuffer bigger = ByteBuffer.allocate(
                    (partial.position() + data.remaining()) * 2);
                partial.flip();
                bigger.put(partial);
                partial = bigger;
            }
            partial.put(data);
            if (last) {
                partial.flip();
                byte[] frame = new byte[partial.remaining()];
                partial.get(frame);
                partial = null;
                handleFrame(frame);
            }
            webSocket.request(Long.MAX_VALUE);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data,
                                       boolean last) {
            webSocket.request(Long.MAX_VALUE);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode,
                                        String reason) {
            synchronized (BridgeClient.this) {
                BridgeClient.this.notifyAll();
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            synchronized (BridgeClient.this) {
                BridgeClient.this.notifyAll();
            }
        }
    }

    private void handleFrame(byte[] frame) {
        if (frame.length < 5) return;
        int type = frame[0] & 0xff;
        int id = ByteBuffer.wrap(frame, 1, 4).getInt();
        byte[] payload = new byte[frame.length - 5];
        System.arraycopy(frame, 5, payload, 0, payload.length);
        switch (type) {
            case 1 -> {
                Stream stream = new Stream(id);
                streams.put(id, stream);
                stream.open(payload);
            }
            case 2 -> {
                Stream stream = streams.get(id);
                if (stream != null) stream.sendToLocal(payload);
            }
            case 3 -> {
                Stream stream = streams.remove(id);
                if (stream != null) stream.closeLocal();
            }
            default -> { }
        }
    }

    /** 一条客户端流 <-> 本地 sing-box 的一条 WS 连接。 */
    private final class Stream {
        private final int id;
        private final Queue<byte[]> pending = new ArrayDeque<>();
        private volatile WebSocket local;
        private volatile boolean closed;

        Stream(int id) {
            this.id = id;
        }

        void open(byte[] earlyData) {
            if (earlyData.length > 0) pending.add(earlyData);
            http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI.create("ws://127.0.0.1:" + localPort + "/vless-argo"),
                    new LocalListener())
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        logger.warn("[Maohi] 桥流 {} 连本地 sing-box 失败: {}",
                            id, err.toString());
                        sendFrame(3, id, new byte[0]);
                        streams.remove(id);
                        return;
                    }
                    local = ws;
                    synchronized (pending) {
                        byte[] item;
                        while ((item = pending.poll()) != null) {
                            sendLocal(ws, item);
                        }
                    }
                    if (closed) closeLocal();
                });
        }

        void sendToLocal(byte[] payload) {
            WebSocket ws = local;
            if (ws == null) {
                synchronized (pending) {
                    if (local == null) {
                        pending.add(payload);
                        return;
                    }
                }
                ws = local;
            }
            if (ws != null && !ws.isOutputClosed()) {
                sendLocal(ws, payload);
            }
        }

        private void sendLocal(WebSocket ws, byte[] payload) {
            synchronized (this) {
                try { ws.sendBinary(ByteBuffer.wrap(payload), true).join(); }
                catch (Exception ignored) { }
            }
        }

        void closeLocal() {
            closed = true;
            WebSocket ws = local;
            if (ws != null) ws.sendClose(WebSocket.NORMAL_CLOSURE, "close");
        }

        private final class LocalListener implements WebSocket.Listener {
            private ByteBuffer partial;

            @Override
            public void onOpen(WebSocket webSocket) {
                webSocket.request(Long.MAX_VALUE);
            }

            @Override
            public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data,
                                             boolean last) {
                if (partial == null) {
                    partial = ByteBuffer.allocate(Math.max(data.remaining(), 8192));
                }
                if (partial.remaining() < data.remaining()) {
                    ByteBuffer bigger = ByteBuffer.allocate(
                        (partial.position() + data.remaining()) * 2);
                    partial.flip();
                    bigger.put(partial);
                    partial = bigger;
                }
                partial.put(data);
                if (last) {
                    partial.flip();
                    byte[] payload = new byte[partial.remaining()];
                    partial.get(payload);
                    partial = null;
                    sendFrame(2, id, payload);
                }
                webSocket.request(Long.MAX_VALUE);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data,
                                           boolean last) {
                webSocket.request(Long.MAX_VALUE);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode,
                                            String reason) {
                streams.remove(id);
                sendFrame(3, id, new byte[0]);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                streams.remove(id);
                sendFrame(3, id, new byte[0]);
            }
        }
    }
}
