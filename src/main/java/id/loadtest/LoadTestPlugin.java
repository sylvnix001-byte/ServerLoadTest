package id.loadtest;

import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.craftbukkit.v1_20_R1.CraftServer;
import org.bukkit.craftbukkit.v1_20_R1.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class LoadTestPlugin extends JavaPlugin implements CommandExecutor, Listener {
    private static final int MAX_BOTS = 600;
    private static final double MIN_SAFE_TPS = 10.0;
    private static final double WALK_SPEED_PER_TICK = 0.215;
    private static final double SPRINT_SPEED_PER_TICK = 0.28;
    private static final double SPAWN_SPREAD_BLOCKS = 20.0;
    private static final double MAX_RADIUS_BLOCKS = 48.0;
    private static final double MAX_RADIUS_SQ = MAX_RADIUS_BLOCKS * MAX_RADIUS_BLOCKS;
    private static final double GRAVITY = 0.08;
    private static final double MAX_FALL_SPEED = -0.78;
    private static final double JUMP_VELOCITY = 0.42;

    private final List<BotAgent> bots = new ArrayList<>();
    private final Set<UUID> botUuids = new HashSet<>();
    private final Random random = new Random();
    private final AtomicInteger teleportAccepts = new AtomicInteger(0);
    private int respawnCount = 0;

    private MinecraftServer nmsServer;
    private ServerLevel nmsLevel;
    private World bukkitWorld;
    private Location baseSpawn;
    private BukkitTask waveTask;
    private BukkitTask moveTask;
    private int targetCount = 0;
    private int batchPerSecond = 15;
    private int nextBotIndex = 0;
    private long startedAtMs = 0L;

    @Override
    public void onEnable() {
        PluginCommand command = getCommand("loadtest");
        if (command != null) {
            command.setExecutor(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("ServerLoadTest 1.4.0 (Paper 1.20.1, kebal + auto accept TP + smooth move) aktif.");
    }

    @Override
    public void onDisable() {
        stopAndCleanup(null);
    }

    // Pastikan bot tidak pernah menerima damage (jatuh, mob, suffocation, dll.)
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onBotDamage(EntityDamageEvent event) {
        if (botUuids.contains(event.getEntity().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage("§ePenggunaan: /loadtest <start [jumlah] [perDetik] | status | stop>");
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "start" -> handleStart(sender, args);
            case "status" -> sendStatus(sender);
            case "stop" -> stopAndCleanup(sender);
            default -> sender.sendMessage("§eSub-perintah tidak dikenal. Gunakan start, status, atau stop.");
        }
        return true;
    }

    private void handleStart(CommandSender sender, String[] args) {
        if (waveTask != null || moveTask != null) {
            sender.sendMessage("§cSimulasi masih berjalan. Jalankan /loadtest stop dulu.");
            return;
        }

        int requested = args.length >= 2 ? parsePositiveInt(args[1], 100) : 100;
        batchPerSecond = args.length >= 3 ? Math.min(parsePositiveInt(args[2], 15), 50) : 15;
        targetCount = Math.min(requested, MAX_BOTS);

        bukkitWorld = Bukkit.getWorlds().get(0);
        baseSpawn = bukkitWorld.getSpawnLocation().clone();
        nmsServer = ((CraftServer) Bukkit.getServer()).getServer();
        nmsLevel = ((CraftWorld) bukkitWorld).getHandle();

        bots.clear();
        botUuids.clear();
        teleportAccepts.set(0);
        respawnCount = 0;
        nextBotIndex = 0;
        startedAtMs = System.currentTimeMillis();

        sender.sendMessage("§aMemulai login massal §f" + targetCount + " §abot ServerPlayer (§f" + batchPerSecond + "§a/detik).");

        // Mulai loop pergerakan segera (delay 1 tick, period 1 tick)
        moveTask = Bukkit.getScheduler().runTaskTimer(this, () -> runMovementTick(sender), 1L, 1L);
        waveTask = Bukkit.getScheduler().runTaskTimer(this, () -> runSpawnWave(sender), 1L, 20L);
    }

    private void runSpawnWave(CommandSender sender) {
        double tps1m = Bukkit.getTPS()[0];
        if (tps1m < MIN_SAFE_TPS) {
            sender.sendMessage(String.format("§cPengaman aktif: TPS turun ke %.2f. Semua bot dikeluarkan.", tps1m));
            stopAndCleanup(null);
            return;
        }

        int remaining = targetCount - bots.size();
        if (remaining <= 0) {
            if (waveTask != null) {
                waveTask.cancel();
                waveTask = null;
            }
            sender.sendMessage("§aSemua §f" + bots.size() + " §abot sudah login dan aktif berjalan/berlari.");
            return;
        }

        int toSpawn = Math.min(remaining, batchPerSecond);
        for (int i = 0; i < toSpawn; i++) {
            int index = ++nextBotIndex;
            try {
                BotAgent agent = spawnPlayerBot(nmsServer, nmsLevel, bukkitWorld, baseSpawn, index);
                bots.add(agent);
            } catch (Throwable t) {
                getLogger().warning("Gagal memunculkan LoadBot_" + index + ": "
                    + t.getClass().getSimpleName() + " - " + t.getMessage());
            }
        }
    }

    private void runMovementTick(CommandSender sender) {
        if (Bukkit.getTPS()[0] < MIN_SAFE_TPS) {
            sender.sendMessage("§cPengaman TPS aktif saat pergerakan. Simulasi dihentikan.");
            stopAndCleanup(null);
            return;
        }

        Iterator<BotAgent> iterator = bots.iterator();
        while (iterator.hasNext()) {
            BotAgent agent = iterator.next();
            try {
                tickBotMovement(agent);
            } catch (Throwable t) {
                String botName = (agent.handle != null && agent.handle.getGameProfile() != null)
                    ? agent.handle.getGameProfile().getName()
                    : "unknown";
                getLogger().warning("Error pada bot " + botName + ": " + t.getMessage());
                if (agent.handle != null) {
                    botUuids.remove(agent.handle.getUUID());
                }
                iterator.remove();
            }
        }
    }

    private Location randomSurfaceLocation(World world, Location center, double spread) {
        double x = center.getX() + (random.nextDouble() - 0.5) * spread;
        double z = center.getZ() + (random.nextDouble() - 0.5) * spread;
        int highestY = world.getHighestBlockYAt((int) Math.floor(x), (int) Math.floor(z));
        double y = highestY + 1.0;
        float yaw = random.nextFloat() * 360.0f;
        return new Location(world, x, y, z, yaw, 0.0f);
    }

    private BotAgent spawnPlayerBot(
        MinecraftServer server,
        ServerLevel level,
        World world,
        Location center,
        int index
    ) {
        String name = "LoadBot_" + index;
        UUID uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        GameProfile profile = new GameProfile(uuid, name);

        ServerPlayer player = new ServerPlayer(server, level, profile);
        Location spawnLoc = randomSurfaceLocation(world, center, SPAWN_SPREAD_BLOCKS);

        player.moveTo(spawnLoc.getX(), spawnLoc.getY(), spawnLoc.getZ(), spawnLoc.getYaw(), 0.0f);
        player.setMaxUpStep(1.0f);
        player.setNoGravity(false);
        player.setInvulnerable(true);
        player.setHealth(player.getMaxHealth());
        player.fallDistance = 0.0f;
        player.setSprinting(true);

        AtomicReference<ServerPlayer> playerRef = new AtomicReference<>(player);
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        connection.channel = new DummyEmbeddedChannel(this, playerRef, teleportAccepts);
        connection.address = DummyEmbeddedChannel.LOCAL_ADDR;

        botUuids.add(uuid);
        server.getPlayerList().placeNewPlayer(connection, player);

        // Pastikan health penuh dan kebal setelah event join selesai diproses plugin lain
        player.setHealth(player.getMaxHealth());
        player.setInvulnerable(true);
        player.fallDistance = 0.0f;

        syncRotations(player, spawnLoc.getYaw());
        player.xo = player.getX();
        player.yo = player.getY();
        player.zo = player.getZ();
        if (player.connection != null) {
            player.connection.resetPosition();
        }

        boolean sprinting = random.nextBoolean();
        player.setSprinting(sprinting);
        return new BotAgent(
            player,
            playerRef,
            spawnLoc.getYaw(),
            20 + random.nextInt(50),
            sprinting,
            0.0,
            spawnLoc.getX(),
            spawnLoc.getZ(),
            0
        );
    }

    private void tickBotMovement(BotAgent agent) {
        ServerPlayer player = agent.handle;
        if (player == null || player.isRemoved()) {
            return;
        }

        // Jaga agar bot selalu kebal, tidak menerima fall damage, dan darah penuh
        player.setInvulnerable(true);
        player.fallDistance = 0.0f;

        if (!player.isAlive()) {
            if (player.deathTime < 20) {
                return;
            }
            respawnCount++;
            Location currentLoc = new Location(
                bukkitWorld,
                player.getX(),
                player.getY(),
                player.getZ(),
                agent.yaw,
                0.0f
            );
            ServerPlayer respawned = nmsServer.getPlayerList().respawn(
                player,
                nmsLevel,
                false,
                currentLoc,
                false,
                PlayerRespawnEvent.RespawnReason.DEATH
            );
            respawned.setMaxUpStep(1.0f);
            respawned.setNoGravity(false);
            respawned.setInvulnerable(true);
            respawned.setHealth(respawned.getMaxHealth());
            respawned.fallDistance = 0.0f;
            respawned.setSprinting(agent.sprinting);
            syncRotations(respawned, agent.yaw);
            respawned.xo = respawned.getX();
            respawned.yo = respawned.getY();
            respawned.zo = respawned.getZ();
            if (respawned.connection != null) {
                respawned.connection.resetPosition();
            }

            agent.handle = respawned;
            agent.playerRef.set(respawned);
            agent.verticalVelocity = 0.0;
            agent.lastX = respawned.getX();
            agent.lastZ = respawned.getZ();
            agent.stuckTicks = 0;
            return;
        }

        double prevX = player.getX();
        double prevY = player.getY();
        double prevZ = player.getZ();
        player.xo = prevX;
        player.yo = prevY;
        player.zo = prevZ;

        agent.ticksUntilTurn--;

        double relX = prevX - baseSpawn.getX();
        double relZ = prevZ - baseSpawn.getZ();
        double distSq = relX * relX + relZ * relZ;

        double movedSq = (prevX - agent.lastX) * (prevX - agent.lastX)
            + (prevZ - agent.lastZ) * (prevZ - agent.lastZ);
        if (movedSq < 0.0025) {
            agent.stuckTicks++;
        } else {
            agent.stuckTicks = 0;
        }
        agent.lastX = prevX;
        agent.lastZ = prevZ;

        if (distSq > MAX_RADIUS_SQ) {
            agent.yaw = (float) Math.toDegrees(Math.atan2(relX, -relZ));
            agent.ticksUntilTurn = 30;
            agent.stuckTicks = 0;
        } else if (agent.ticksUntilTurn <= 0 || player.horizontalCollision || agent.stuckTicks >= 10) {
            agent.yaw = normalizeYaw(agent.yaw + 60.0f + random.nextFloat() * 180.0f);
            agent.ticksUntilTurn = 25 + random.nextInt(60);
            agent.stuckTicks = 0;
            agent.sprinting = random.nextDouble() < 0.65;
        }

        double speed = agent.sprinting ? SPRINT_SPEED_PER_TICK : WALK_SPEED_PER_TICK;
        double rad = Math.toRadians(agent.yaw);
        double dx = -Math.sin(rad) * speed;
        double dz = Math.cos(rad) * speed;

        if (player.onGround()) {
            if (random.nextInt(45) == 0) {
                agent.verticalVelocity = JUMP_VELOCITY;
            } else {
                agent.verticalVelocity = -0.02;
            }
        } else {
            agent.verticalVelocity = Math.max(agent.verticalVelocity - GRAVITY, MAX_FALL_SPEED);
        }

        syncRotations(player, agent.yaw);
        player.setSprinting(agent.sprinting);

        // Jangan set hurtMarked/hasImpulse = true tiap tick agar tidak memicu velocity snap/teleport
        player.hurtMarked = false;
        player.hasImpulse = false;
        player.setDeltaMovement(dx, agent.verticalVelocity, dz);
        player.move(MoverType.SELF, new Vec3(dx, agent.verticalVelocity, dz));

        if (player.onGround() && agent.verticalVelocity < 0.0) {
            agent.verticalVelocity = 0.0;
        }
        player.fallDistance = 0.0f;

        if (player.connection != null) {
            player.connection.resetPosition();
        }
    }

    private static void syncRotations(ServerPlayer player, float yaw) {
        float normalized = normalizeYaw(yaw);
        player.yRotO = player.getYRot();
        player.yHeadRotO = player.getYHeadRot();
        player.yBodyRotO = player.yBodyRot;
        player.setYRot(normalized);
        player.setYHeadRot(normalized);
        player.yBodyRot = normalized;
        player.setXRot(0.0f);
    }

    private static float normalizeYaw(float yaw) {
        float wrapped = yaw % 360.0f;
        if (wrapped < 0.0f) {
            wrapped += 360.0f;
        }
        return wrapped;
    }

    private void sendStatus(CommandSender sender) {
        double[] tps = Bukkit.getTPS();
        double mspt = Bukkit.getAverageTickTime();
        Runtime runtime = Runtime.getRuntime();
        long usedMb = (runtime.totalMemory() - runtime.freeMemory()) / 1048576L;
        long maxMb = runtime.maxMemory() / 1048576L;
        long elapsedSec = startedAtMs == 0L ? 0L : (System.currentTimeMillis() - startedAtMs) / 1000L;

        sender.sendMessage("§6=== Status ServerLoadTest ===");
        sender.sendMessage("§7Bot pemain aktif: §f" + bots.size() + " / " + targetCount);
        sender.sendMessage("§7Total player online (termasuk bot): §f" + Bukkit.getOnlinePlayers().size());
        sender.sendMessage("§7Auto-accept TP: §f" + teleportAccepts.get() + " §7| Respawn/Mati: §f" + respawnCount);
        sender.sendMessage(String.format("§7TPS (1m/5m/15m): §f%.2f / %.2f / %.2f", tps[0], tps[1], tps[2]));
        sender.sendMessage(String.format("§7MSPT rata-rata: §f%.2f ms", mspt));
        sender.sendMessage("§7Heap JVM: §f" + usedMb + " MB / " + maxMb + " MB");
        sender.sendMessage("§7Durasi berjalan: §f" + elapsedSec + " detik");
    }

    private void stopAndCleanup(CommandSender sender) {
        if (waveTask != null) {
            waveTask.cancel();
            waveTask = null;
        }
        if (moveTask != null) {
            moveTask.cancel();
            moveTask = null;
        }

        MinecraftServer server = nmsServer != null
            ? nmsServer
            : ((CraftServer) Bukkit.getServer()).getServer();

        int removed = 0;
        for (BotAgent agent : bots) {
            try {
                if (agent.handle != null) {
                    server.getPlayerList().remove(agent.handle);
                    removed++;
                }
            } catch (Throwable ignored) {
            }
        }
        bots.clear();
        botUuids.clear();
        nmsLevel = null;
        bukkitWorld = null;
        targetCount = 0;
        nextBotIndex = 0;
        startedAtMs = 0L;

        if (sender != null) {
            sender.sendMessage("§eSimulasi dihentikan. §f" + removed + " §ebot pemain telah dikeluarkan.");
        }
    }

    private int parsePositiveInt(String raw, int fallback) {
        try {
            int parsed = Integer.parseInt(raw);
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static final class BotAgent {
        ServerPlayer handle;
        final AtomicReference<ServerPlayer> playerRef;
        float yaw;
        int ticksUntilTurn;
        boolean sprinting;
        double verticalVelocity;
        double lastX;
        double lastZ;
        int stuckTicks;

        BotAgent(
            ServerPlayer handle,
            AtomicReference<ServerPlayer> playerRef,
            float yaw,
            int ticksUntilTurn,
            boolean sprinting,
            double verticalVelocity,
            double lastX,
            double lastZ,
            int stuckTicks
        ) {
            this.handle = handle;
            this.playerRef = playerRef;
            this.yaw = yaw;
            this.ticksUntilTurn = ticksUntilTurn;
            this.sprinting = sprinting;
            this.verticalVelocity = verticalVelocity;
            this.lastX = lastX;
            this.lastZ = lastZ;
            this.stuckTicks = stuckTicks;
        }
    }

    private static final class DummyEmbeddedChannel extends EmbeddedChannel {
        static final SocketAddress LOCAL_ADDR = new InetSocketAddress("127.0.0.1", 0);

        DummyEmbeddedChannel(
            LoadTestPlugin plugin,
            AtomicReference<ServerPlayer> playerRef,
            AtomicInteger teleportAccepts
        ) {
            super();
            pipeline().addLast("discard_outbound", new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    // Otomatis balas konfirmasi teleport dari server agar awaitingPositionFromClient di-clear
                    if (msg instanceof ClientboundPlayerPositionPacket posPacket) {
                        int teleportId = posPacket.getId();
                        Runnable acceptTask = () -> {
                            ServerPlayer current = playerRef.get();
                            if (current != null && !current.isRemoved() && current.connection != null) {
                                current.connection.handleAcceptTeleportPacket(
                                    new ServerboundAcceptTeleportationPacket(teleportId)
                                );
                                teleportAccepts.incrementAndGet();
                            }
                        };
                        if (Bukkit.isPrimaryThread()) {
                            acceptTask.run();
                        } else if (plugin.isEnabled()) {
                            Bukkit.getScheduler().runTask(plugin, acceptTask);
                        }
                    }
                    ReferenceCountUtil.release(msg);
                    promise.setSuccess();
                }
            });
        }

        @Override
        public SocketAddress remoteAddress() {
            return LOCAL_ADDR;
        }

        @Override
        public SocketAddress localAddress() {
            return LOCAL_ADDR;
        }
    }
}
