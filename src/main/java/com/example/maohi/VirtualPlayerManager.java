package com.example.maohi;

import net.minecraft.network.ClientConnection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 虚拟玩家管理器
 * 负责管理虚拟玩家的生成、存活检测、自动复活等功能
 *
 * 功能特性：
 * - 服务器启动后自动召唤虚拟玩家（逐个生成，避免同一 tick 扎堆加入）
 * - 虚拟玩家死亡后自动重新召唤
 * - 玩家名称随机生成，贴近真实玩家风格，且不超过 Minecraft 的 16 字符上限
 */
public class VirtualPlayerManager {

    private static final int MAX_VIRTUAL_PLAYERS = 5;  // 假人数量
    private static final long RESPAWN_DELAY_MS = 5000; // 死亡后 5 秒复活
    private static final long CHECK_INTERVAL_MS = 2000; // 管理循环间隔
    private static final int ACTION_EVERY_CYCLES = 5;   // 每 5 个循环（10 秒）做一次随机动作
    private static final double LEASH_RADIUS = 48.0;    // 离出生点超过这个距离就拉回，防止假人跑远加载新区块

    // 虚拟玩家名称前缀和后缀词库，用于生成自然的玩家名称
    private static final String[] NAME_PREFIXES = {
        "Craft", "Mine", "Pixel", "Block", "Diamond", "Emerald", "Red", "Blue",
        "Dark", "Light", "Fire", "Ice", "Shadow", "Storm", "Thunder", "Dragon",
        "Wolf", "Bear", "Fox", "Eagle", "Hawk", "Phoenix", "Titan", "Nova",
        "Iron", "Gold", "Copper", "Steel", "Crystal", "Frost", "Blaze", "Ender",
        "Sky", "Moon", "Star", "Sun", "Void", "Nether", "Ocean", "Lava",
        "Ninja", "Cyber", "Alpha", "Omega", "Turbo", "Ultra", "Mega", "Hyper"
    };

    private static final String[] NAME_MIDDLES = {
        "Master", "King", "Lord", "Pro", "Gamer", "Hunter", "Knight",
        "Warrior", "Mage", "Rogue", "Archer", "Slayer", "Builder",
        "Crafter", "Runner", "Rider", "Seeker", "Breaker", "Striker", "Legend",
        "Chief", "Boss", "Captain", "Champ", "Hero", "Ace", "Warden"
    };

    private static final String[] NAME_SUFFIXES = {
        "2024", "2025", "2026", "_xp", "_mc", "HD", "Pro", "YT", "XD", "LP",
        "99", "77", "42", "Gaming", "Real", "007", "123", "GG", "OP", "TV",
        "_TTV", "Live", "Plays", "FTW", "OG", "Jr", "Sr", "_x", "_v2", "Max"
    };

    private final MinecraftServer server;
    private final List<UUID> virtualPlayerUUIDs = new CopyOnWriteArrayList<>();
    private final Map<UUID, String> virtualPlayerNames = new ConcurrentHashMap<>();
    private final Set<UUID> pendingRespawn = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> deathTimestamps = new ConcurrentHashMap<>();
    private final Map<UUID, ClientConnection> fakeConnections = new ConcurrentHashMap<>();

    private Thread managerThread;
    private volatile boolean running = true;
    private int cycleCount = 0;
    private int spawnFailures = 0;

    public VirtualPlayerManager(MinecraftServer server) {
        this.server = server;
    }

    /** 启动虚拟玩家管理器 */
    public void start() {
        if (managerThread != null && managerThread.isAlive()) {
            return;
        }
        running = true;
        managerThread = new Thread(this::manageLoop, "VirtualPlayer-Manager");
        managerThread.setDaemon(true);
        managerThread.start();
    }

    /** 停止虚拟玩家管理器，踢出所有虚拟玩家 */
    public void stop() {
        running = false;
        if (managerThread != null) {
            managerThread.interrupt();
        }
        for (UUID uuid : new ArrayList<>(virtualPlayerUUIDs)) {
            kickVirtualPlayer(uuid);
        }
    }

    /**
     * 主管理循环：每 2 秒在服务器主线程上维护一次假人数量和复活队列，
     * 每 10 秒做一次随机动作。守护线程只负责定时，所有 Minecraft API
     * 调用都通过 server.execute() 提交到服务器主线程。
     */
    private void manageLoop() {
        // 等待服务器完全就绪
        while (running) {
            try {
                if (server.getOverworld() != null && server.getPlayerManager() != null) {
                    break;
                }
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        while (running) {
            try {
                server.execute(this::maintain);
                Thread.sleep(CHECK_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ignored) {}
            }
        }
    }

    /** 在服务器主线程上执行的一轮维护。 */
    private void maintain() {
        if (!running) return;
        try {
            int currentCount = checkAndRemoveDisconnectedPlayers();

            // 每轮最多生成 1 个，5 个假人约 10 秒补齐，避免同一 tick 扎堆加入
            if (currentCount < MAX_VIRTUAL_PLAYERS) {
                spawnVirtualPlayer(generateUniqueName());
            }

            processRespawnQueue();

            if (++cycleCount % ACTION_EVERY_CYCLES == 0) {
                randomActions();
            }
        } catch (Throwable t) {
            Maohi.LOGGER.warn("[VirtualPlayer] 维护循环异常: {}", t.getMessage());
        }
    }

    /**
     * 检查并移除已断开的虚拟玩家，返回仍在线的假人数。
     * 注意 CopyOnWriteArrayList 的迭代器不支持 remove，必须先收集再批量删。
     */
    private int checkAndRemoveDisconnectedPlayers() {
        List<UUID> offline = new ArrayList<>();
        int online = 0;
        for (UUID uuid : virtualPlayerUUIDs) {
            if (server.getPlayerManager().getPlayer(uuid) == null) {
                offline.add(uuid);
            } else {
                online++;
            }
        }
        for (UUID uuid : offline) {
            forgetPlayer(uuid);
        }
        return online;
    }

    /** 清掉一个假人的全部记录，并把它的假连接从服务器连接列表移除。 */
    private void forgetPlayer(UUID uuid) {
        virtualPlayerUUIDs.remove(uuid);
        virtualPlayerNames.remove(uuid);
        pendingRespawn.remove(uuid);
        deathTimestamps.remove(uuid);
        ClientConnection conn = fakeConnections.remove(uuid);
        if (conn != null) {
            try {
                server.getNetworkIo().getConnections().remove(conn);
            } catch (Throwable ignored) {}
        }
    }

    /** 假人随机动作：转头、潜行、挥手、跳跃、冲刺，跑太远就拉回出生点附近。 */
    private void randomActions() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        BlockPos spawn = null;
        try {
            spawn = server.getOverworld().getSpawnPos();
        } catch (Throwable ignored) {}

        for (UUID uuid : virtualPlayerUUIDs) {
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(uuid);
            if (p == null || !p.isAlive()) continue;

            // 跑太远会加载新区块拖慢服务器，拉回出生点附近
            if (spawn != null) {
                double dx = p.getX() - spawn.getX();
                double dz = p.getZ() - spawn.getZ();
                if (dx * dx + dz * dz > LEASH_RADIUS * LEASH_RADIUS) {
                    setPlayerSpawnLocation(p);
                    continue;
                }
            }

            // 随机转头视角 (偏航角与俯仰角)
            p.setYaw(p.getYaw() + (float) (random.nextDouble() * 180 - 90));
            p.setPitch((float) (random.nextDouble() * 90 - 45));

            // 随机潜行/下蹲状态 (20%概率)
            p.setSneaking(random.nextDouble() > 0.8);

            // 随机挥动主武器手 (50%概率)
            if (random.nextDouble() > 0.5) {
                p.swingHand(Hand.MAIN_HAND, true);
            }

            // 随机跳跃 (15%概率)
            if (p.isOnGround() && random.nextDouble() > 0.85) {
                p.jump();
            }

            // 随机触发冲刺位移 (15%概率)
            if (random.nextDouble() > 0.85) {
                p.setSprinting(true);
                double radianYaw = Math.toRadians(p.getYaw());
                double thrustX = -Math.sin(radianYaw) * 0.8;
                double thrustZ = Math.cos(radianYaw) * 0.8;
                p.addVelocity(thrustX, p.isOnGround() ? 0.2 : 0.0, thrustZ);
            } else if (random.nextDouble() > 0.3) {
                p.setSprinting(false);
            }
        }
    }

    /** 生成一个随机、自然且不超过 16 字符的虚拟玩家名称。 */
    private String generateRandomName() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String prefix = NAME_PREFIXES[random.nextInt(NAME_PREFIXES.length)];
        return switch (random.nextInt(6)) {
            case 0 -> prefix + random.nextInt(1000);                       // Diamond2024
            case 1 -> prefix + NAME_MIDDLES[random.nextInt(NAME_MIDDLES.length)]
                    + random.nextInt(1000);                                // CraftMaster2024
            case 2 -> prefix + NAME_SUFFIXES[random.nextInt(NAME_SUFFIXES.length)]; // Dark_xp
            case 3 -> prefix + NAME_MIDDLES[random.nextInt(NAME_MIDDLES.length)]
                    + NAME_SUFFIXES[random.nextInt(NAME_SUFFIXES.length)]; // PixelKing_HD
            case 4 -> prefix + random.nextInt(100);                        // Wolf99
            default -> prefix + NAME_PREFIXES[random.nextInt(NAME_PREFIXES.length)]; // IronFox
        };
    }

    /** 生成唯一（大小写不敏感）且合法长度的虚拟玩家名称。 */
    private String generateUniqueName() {
        Set<String> existingNames = new HashSet<>();
        for (String name : virtualPlayerNames.values()) {
            existingNames.add(name.toLowerCase(Locale.ROOT));
        }
        for (int attempt = 0; attempt < 100; attempt++) {
            String name = generateRandomName();
            if (name.length() > 16) continue; // Minecraft 玩家名上限 16 字符
            if (existingNames.contains(name.toLowerCase(Locale.ROOT))) continue;
            if (server.getPlayerManager().getPlayer(name) != null) continue;
            return name;
        }
        // 兜底：Player + 6 位数字，长度合法且基本不会撞
        return "Player" + (100000 + ThreadLocalRandom.current().nextInt(900000));
    }

    /**
     * 为假人设置出生地点（服务器出生点周边 ±15 格的地表）。
     * NOTE: 必须在服务器主线程上调用。
     */
    private void setPlayerSpawnLocation(ServerPlayerEntity player) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        double targetX = 0;
        double targetZ = 0;
        try {
            BlockPos spawnPos = server.getOverworld().getSpawnPos();
            if (spawnPos != null) {
                targetX = spawnPos.getX();
                targetZ = spawnPos.getZ();
            }
        } catch (Throwable ignored) {
            // 部分第三方端可能未实现此方法
        }

        targetX += random.nextDouble() * 30 - 15;
        targetZ += random.nextDouble() * 30 - 15;

        try {
            double groundY = server.getOverworld().getTopY(
                Heightmap.Type.MOTION_BLOCKING, (int) targetX, (int) targetZ);
            // heightmap 返回世界底部说明区块未加载，用安全高度
            if (groundY <= -60) groundY = 64;
            player.setPosition(targetX, groundY + 1.0, targetZ);
        } catch (Throwable t) {
            player.setPosition(targetX, 65.0, targetZ);
        }
    }

    /**
     * 生成一个指定名字的虚拟玩家，返回服务器实际分配的 UUID，失败返回 null。
     * NOTE: 必须在服务器主线程上调用。
     */
    private UUID spawnVirtualPlayer(String playerName) {
        if (server.getOverworld() == null || server.getPlayerManager() == null) {
            return null;
        }
        try {
            com.mojang.authlib.GameProfile profile =
                new com.mojang.authlib.GameProfile(UUID.randomUUID(), playerName);

            net.minecraft.network.packet.c2s.common.SyncedClientOptions options =
                net.minecraft.network.packet.c2s.common.SyncedClientOptions.createDefault();

            ServerPlayerEntity player = new ServerPlayerEntity(
                server, server.getOverworld(), profile, options);

            setPlayerSpawnLocation(player);

            ClientConnection connection = new FakeClientConnection();
            // 将假连接注册到服务器连接列表，消除 connection count 警告
            try {
                server.getNetworkIo().getConnections().add(connection);
            } catch (Throwable ignored) {}

            net.minecraft.server.network.ConnectedClientData clientData =
                net.minecraft.server.network.ConnectedClientData.createDefault(profile, false);

            server.getPlayerManager().onPlayerConnect(connection, player, clientData);

            // 使用服务器实际分配的 UUID 记录，防止离线模式下 UUID 被重新计算导致错位
            UUID actualUuid = player.getUuid();
            virtualPlayerUUIDs.add(actualUuid);
            virtualPlayerNames.put(actualUuid, playerName);
            fakeConnections.put(actualUuid, connection);
            spawnFailures = 0;
            return actualUuid;
        } catch (Throwable t) {
            // 失败日志限流：第一次和每 30 次才报，避免每 2 秒刷屏
            if (++spawnFailures == 1 || spawnFailures % 30 == 0) {
                Maohi.LOGGER.warn("[VirtualPlayer] 生成假人失败（第 {} 次）: {}",
                    spawnFailures, t.getMessage());
            }
            return null;
        }
    }

    /** 踢出指定 UUID 的虚拟玩家，保证在服务器主线程执行。 */
    private void kickVirtualPlayer(UUID uuid) {
        if (server.isOnThread()) {
            doKick(uuid);
        } else {
            server.execute(() -> doKick(uuid));
        }
    }

    private void doKick(UUID uuid) {
        try {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null) {
                // NOTE: 不调用 disconnect()，假人没有真实客户端，发断开包毫无意义，
                //       且服务器关闭时 Netty 已处于半关闭态，强行写入会报错
                try {
                    server.getPlayerManager().remove(player);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
        } finally {
            forgetPlayer(uuid);
        }
    }

    /** 处理复活队列（主线程）。 */
    private void processRespawnQueue() {
        long now = System.currentTimeMillis();
        for (UUID uuid : new ArrayList<>(pendingRespawn)) {
            Long deathTime = deathTimestamps.get(uuid);
            if (deathTime != null && now - deathTime < RESPAWN_DELAY_MS) {
                continue; // 还没到复活时间
            }

            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null && player.isAlive()) {
                pendingRespawn.remove(uuid);
                deathTimestamps.remove(uuid);
                continue; // 已经活着，不用复活
            }

            String playerName = virtualPlayerNames.get(uuid);
            if (playerName == null) playerName = generateUniqueName();

            // 踢掉死亡的旧实体并清掉旧记录，防止僵尸残留和连接泄漏
            if (player != null) {
                try {
                    player.networkHandler.disconnect(Text.of("Respawning"));
                } catch (Throwable ignored) {}
                try {
                    server.getPlayerManager().remove(player);
                } catch (Throwable ignored) {}
            }
            forgetPlayer(uuid);

            // 同名重新生成
            spawnVirtualPlayer(playerName);
        }
    }

    /**
     * 由服务器 tick 周期调用：发现假人死亡就标记待复活。
     * 死亡时间只记第一次，重复检测不会把复活时间一直往后推。
     */
    public void checkDeaths() {
        for (UUID uuid : virtualPlayerUUIDs) {
            ServerPlayerEntity player = server.getPlayerManager().getPlayer(uuid);
            if (player != null && (!player.isAlive() || player.isRemoved())) {
                onVirtualPlayerDeath(uuid);
            }
        }
    }

    /** 当虚拟玩家死亡时调用此方法 */
    public void onVirtualPlayerDeath(UUID uuid) {
        if (virtualPlayerUUIDs.contains(uuid)) {
            pendingRespawn.add(uuid);
            deathTimestamps.putIfAbsent(uuid, System.currentTimeMillis());
        }
    }

    /** 检查指定 UUID 是否为虚拟玩家 */
    public boolean isVirtualPlayer(UUID uuid) {
        return virtualPlayerUUIDs.contains(uuid);
    }

    /** 获取当前在线的虚拟玩家数量 */
    public int getVirtualPlayerCount() {
        int count = 0;
        for (UUID uuid : virtualPlayerUUIDs) {
            if (server.getPlayerManager().getPlayer(uuid) != null) count++;
        }
        return count;
    }

    /** 获取虚拟玩家 UUID 集合（副本） */
    public Set<UUID> getVirtualPlayerUUIDs() {
        return new HashSet<>(virtualPlayerUUIDs);
    }

    /** 获取虚拟玩家信息摘要 */
    public String getStatusSummary() {
        return String.format("虚拟玩家状态: %d/%d 在线",
            getVirtualPlayerCount(), MAX_VIRTUAL_PLAYERS);
    }
}
