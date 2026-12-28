package com.example.maohi;

import net.minecraft.network.ClientConnection;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.PacketCallbacks;
import net.minecraft.network.packet.Packet;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.ThreadLocalRandom;

public class FakeClientConnection extends ClientConnection {

    // ClientConnection 的 channel / address 字段只反射查找一次，之后复用
    private static final Field CHANNEL_FIELD = findField(
        f -> io.netty.channel.Channel.class.isAssignableFrom(f.getType()));
    private static final Field ADDRESS_FIELD = findField(
        f -> f.getType() == SocketAddress.class);

    private interface FieldMatcher {
        boolean matches(Field f);
    }

    // 按类型搜索字段，不依赖映射名称，兼容所有 Fabric 运行时
    private static Field findField(FieldMatcher matcher) {
        try {
            for (Field f : ClientConnection.class.getDeclaredFields()) {
                if (matcher.matches(f)) {
                    f.setAccessible(true);
                    return f;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // 在构造时一次性生成并固定这个假 IP，防止每次调用 getAddress() 返回不同值导致日志前后不一致
    private final InetSocketAddress fakeAddress;

    public FakeClientConnection() {
        super(NetworkSide.SERVERBOUND);
        this.fakeAddress = randomPublicAddress();

        // 使用自定义的 EmbeddedChannel 子类，覆盖 remoteAddress() 返回伪造 IP
        // NOTE: Minecraft 日志系统 (PlayerManager.onPlayerConnect) 直接从 channel.remoteAddress() 取值打印，
        //       如果不在此层注入，日志会显示 [local] 而非我们的假 IP
        io.netty.channel.embedded.EmbeddedChannel embeddedChannel =
            new io.netty.channel.embedded.EmbeddedChannel() {
                @Override
                public SocketAddress remoteAddress() {
                    return fakeAddress;
                }

                @Override
                public SocketAddress localAddress() {
                    return fakeAddress;
                }

                // 以下覆盖是兜底防线：即使 ClientConnection 父类私有方法绕过
                // 我们的 send()/tick() 拦截直接操作 channel，也不会触发 ClosedChannelException
                @Override
                public boolean isActive() {
                    return true;
                }

                @Override
                public boolean isOpen() {
                    return true;
                }

                @Override
                public io.netty.channel.ChannelFuture write(Object msg) {
                    io.netty.util.ReferenceCountUtil.release(msg);
                    return newSucceededFuture();
                }

                @Override
                public io.netty.channel.ChannelFuture write(
                        Object msg, io.netty.channel.ChannelPromise promise) {
                    io.netty.util.ReferenceCountUtil.release(msg);
                    promise.trySuccess();
                    return promise;
                }

                @Override
                public io.netty.channel.ChannelFuture writeAndFlush(Object msg) {
                    io.netty.util.ReferenceCountUtil.release(msg);
                    return newSucceededFuture();
                }

                @Override
                public io.netty.channel.ChannelFuture writeAndFlush(
                        Object msg, io.netty.channel.ChannelPromise promise) {
                    io.netty.util.ReferenceCountUtil.release(msg);
                    promise.trySuccess();
                    return promise;
                }
            };

        try {
            if (CHANNEL_FIELD != null) CHANNEL_FIELD.set(this, embeddedChannel);
        } catch (Exception ignored) {}

        // address 字段正常情况下由 channelActive() 回调赋值，但我们绕过了 Netty 管道初始化，
        // 导致它为 null，Minecraft 日志判定为本地连接后显示 [local]，所以手动注入
        try {
            if (ADDRESS_FIELD != null) ADDRESS_FIELD.set(this, fakeAddress);
        } catch (Exception ignored) {}
    }

    /** 生成一个看起来真实的公网 IP（避开私有/保留网段）。 */
    private static InetSocketAddress randomPublicAddress() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int ip1, ip2, ip3, ip4;
        do {
            ip1 = random.nextInt(1, 224); // 排除组播/保留的 224+
            ip2 = random.nextInt(256);
            ip3 = random.nextInt(256);
            ip4 = random.nextInt(1, 255);
        } while (!isPublic(ip1, ip2));
        int port = random.nextInt(10000, 60000);
        return new InetSocketAddress(ip1 + "." + ip2 + "." + ip3 + "." + ip4, port);
    }

    private static boolean isPublic(int ip1, int ip2) {
        if (ip1 == 10 || ip1 == 127) return false;                    // 私有 / 回环
        if (ip1 == 172 && ip2 >= 16 && ip2 <= 31) return false;       // 私有
        if (ip1 == 192 && ip2 == 168) return false;                   // 私有
        if (ip1 == 169 && ip2 == 254) return false;                   // 链路本地
        if (ip1 == 100 && ip2 >= 64 && ip2 <= 127) return false;      // CGNAT
        if (ip1 == 192 && ip2 == 0) return false;                     // 保留
        if (ip1 == 198 && (ip2 == 18 || ip2 == 19)) return false;     // 基准测试
        return true;
    }

    public void disableAutoRead() {
    }

    public void handleDisconnection() {
    }

    @Override
    public void disconnect(net.minecraft.text.Text disconnectReason) {
        // 假人不需要处理任何网络断开请求（它没有真实连接），
        // 彻底切断源头，防止其继续深入调用到底层的 channel.close() 从而引发后续报错
    }

    public boolean isOpen() {
        return true;
    }

    public void send(Packet<?> packet) {
        inspectPacket(packet);
    }

    public void send(Packet<?> packet, @Nullable PacketCallbacks callbacks) {
        inspectPacket(packet);
    }

    public void send(Packet<?> packet, @Nullable PacketCallbacks callbacks, boolean flush) {
        inspectPacket(packet);
    }

    /** 假人收到的包直接丢弃，不做任何处理。 */
    private void inspectPacket(Packet<?> packet) {
    }

    @Override
    public void tick() {
        // 切断 ServerNetworkIo 的 tick 循环推送，防止向 EmbeddedChannel 写入导致 StacklessClosedChannelException
    }

    public void flush() {
    }

    public boolean hasChannel() {
        return true;
    }

    public boolean isChannelOpen() {
        return true;
    }

    // 伪造逼真的玩家加入公网 IP，彻底消灭控制台里一眼假的 [local]
    @Override
    public SocketAddress getAddress() {
        return fakeAddress;
    }

    @Override
    public boolean isLocal() {
        return false;
    }

    // 适配 1.20+ 的新版 API，防止被高版本专用的 getAddressAsString() 漏掉
    public String getAddressAsString(boolean logIps) {
        return fakeAddress.toString();
    }
}
