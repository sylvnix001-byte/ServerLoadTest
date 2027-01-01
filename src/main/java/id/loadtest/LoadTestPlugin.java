package id.loadtest;

import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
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
import org.bukkit.craftbukkit.v1_20_R1.CraftServer;
import org.bukkit.craftbukkit.v1_20_R1.CraftWorld;
import org.bukkit.event.player.PlayerRespawnEvent.RespawnReason;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

public class LoadTestPlugin extends JavaPlugin implements CommandExecutor {

    private static final int MAX_BOTS = 600;
    private static final double MIN_SAFE_TPS = 10.0;
    private static final double RUN_SPEED_PER_TICK = 0.25;
    private static final double SPAWN_SPREAD_BLOCKS = 20.0;
    private static final double MAX_RADIUS_BLOCKS = 48.0;

    private final List<BotAgent> bots = new ArrayList<>();
    private final Random random = new Random();
    private MinecraftServer nmsServer;
    private ServerLevel nmsLevel;
    private World bukkitWorld;
    private Location baseSpawn;
    private BukkitTask waveTask;
    private BukkitTask moveTask;
    private int targetCount = 0;
    private int batchPerSecond = 15;
    private long startedAtMs = 0L;

    private static final class BotAgent {
        ServerPlayer handle;
        float yaw;
        int ticksUntilTurn;

        BotAgent(ServerPlayer handle, float yaw, int ticksUntilTurn) {
            this.handle = handle;
            this.yaw = yaw;
            this.ticksUntilTurn = ticksUntilTurn;
        }
    }

    private static final class DummyEmbeddedChannel extends EmbeddedChannel {
        private static final SocketAddress LOCAL_ADDR = new InetSocketAddress("127.0.0.1", 0);

        DummyEmbeddedChannel() {
            pipeline().addLast("discard_outbound", new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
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

    @Override
    public void onEnable() {
        var cmd = getCommand("loadtest");
        if (cmd != null) {
            cmd.setExecutor(this);
        }
        getLogger().info("ServerLoadTest 1.2.5 (Paper 1.20.1, maks 600 bot, smooth run) aktif.");
    }

    @Override
    public void onDisable() {
        stopAndCleanup(null);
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
        startedAtMs = System.currentTimeMillis();

        sender.sendMessage("§aMemulai login massal §f" + targetCount + " §abot ServerPlayer (" + batchPerSecond + "/detik).");

        waveTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            double currentTps = Bukkit.getTPS()[0];
            if (currentTps < MIN_SAFE_TPS) {
                sender.sendMessage(String.format("§cPengaman aktif: TPS turun ke %.2f. Semua bot dikeluarkan.", currentTps));
                stopAndCleanup(null);
                return;
            }

            int remaining = targetCount - bots.size();
            if (remaining <= 0) {
                waveTask.cancel();
                waveTask = null;
                sender.sendMessage("§aSemua §f" + bots.size() + " §abot sudah login dan aktif berlarian.");
                return;
            }

            int spawnNow = Math.min(remaining, batchPerSecond);
            for (int i = 0; i < spawnNow; i++) {
                int idx = bots.size() + 1;
                try {
                    BotAgent agent = spawnPlayerBot(nmsServer, nmsLevel, bukkitWorld, baseSpawn, idx);
                    bots.add(agent);
                } catch (Throwable t) {
                    getLogger().severe("Gagal memunculkan LoadBot_" + idx + ": " + t.getClass().getSimpleName() + " - " + t.getMessage());
                    stopAndCleanup(sender);
                    return;
                }
            }
        }, 1L, 20L);

        moveTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (Bukkit.getTPS()[0] < MIN_SAFE_TPS) {
                sender.sendMessage("§cPengaman TPS aktif saat pergerakan. Simulasi dihentikan.");
                stopAndCleanup(null);
                return;
            }

            for (BotAgent bot : bots) {
                try {
                    tickBotMovement(bot);
                } catch (Throwable t) {
                    getLogger().warning("Error pada bot " + bot.handle.getGameProfile().getName() + ": " + t.getMessage());
                    stopAndCleanup(sender);
                    return;
                }
            }
        }, 2L, 1L);
    }

    private Location randomSurfaceLocation(World world, Location center, double spread) {
        double x = center.getX() + (random.nextDouble() - 0.5) * spread;
        double z = center.getZ() + (random.nextDouble() - 0.5) * spread;
        double y = world.getHighestBlockYAt((int) Math.floor(x), (int) Math.floor(z)) + 1.0;
        float yaw = random.nextFloat() * 360.0F;
        return new Location(world, x, y, z, yaw, 0.0F);
    }

    private BotAgent spawnPlayerBot(
            MinecraftServer server,
            ServerLevel level,
            World world,
            Location spawn,
            int index
    ) {
        String name = "LoadBot_" + index;
        UUID offlineUuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        GameProfile profile = new GameProfile(offlineUuid, name);

        ServerPlayer player = new ServerPlayer(server, level, profile);
        Location loc = randomSurfaceLocation(world, spawn, SPAWN_SPREAD_BLOCKS);

        player.moveTo(loc.getX(), loc.getY(), loc.getZ(), loc.getYaw(), 0.0F);
        player.setMaxUpStep(1.0F);
        player.setInvulnerable(true);
        player.setSprinting(true);

        Connection localConnection = new Connection(PacketFlow.SERVERBOUND);
        localConnection.channel = new DummyEmbeddedChannel();
        localConnection.address = DummyEmbeddedChannel.LOCAL_ADDR;

        server.getPlayerList().placeNewPlayer(localConnection, player);
        return new BotAgent(player, loc.getYaw(), 20 + random.nextInt(50));
    }

    private void tickBotMovement(BotAgent bot) {
        ServerPlayer p = bot.handle;
        if (p == null || p.hasDisconnected()) {
            return;
        }

        if (!p.isAlive()) {
            if (p.deathTime < 20) {
                return;
            }
            Location respawnLoc = randomSurfaceLocation(bukkitWorld, baseSpawn, SPAWN_SPREAD_BLOCKS);
            ServerPlayer respawned = nmsServer.getPlayerList().respawn(
                    p,
                    nmsLevel,
                    false,
                    respawnLoc,
                    false,
                    RespawnReason.DEATH
            );
            respawned.setMaxUpStep(1.0F);
            respawned.setInvulnerable(true);
            respawned.setSprinting(true);
            bot.handle = respawned;
            bot.yaw = respawnLoc.getYaw();
            bot.ticksUntilTurn = 20 + random.nextInt(50);
            return;
        }

        bot.ticksUntilTurn--;
        double dx = p.getX() - baseSpawn.getX();
        double dz = p.getZ() - baseSpawn.getZ();
        if ((dx * dx) + (dz * dz) > (MAX_RADIUS_BLOCKS * MAX_RADIUS_BLOCKS)) {
            bot.yaw = (float) Math.toDegrees(Math.atan2(dx, -dz));
            bot.ticksUntilTurn = 30;
        } else if (bot.ticksUntilTurn <= 0 || p.horizontalCollision) {
            bot.yaw = (bot.yaw + 60.0F + random.nextFloat() * 180.0F) % 360.0F;
            bot.ticksUntilTurn = 25 + random.nextInt(60);
        }

        double rad = Math.toRadians(bot.yaw);
        double vx = -Math.sin(rad) * RUN_SPEED_PER_TICK;
        double vz = Math.cos(rad) * RUN_SPEED_PER_TICK;
        double vy = p.onGround() && random.nextInt(35) == 0 ? 0.42 : Math.max(p.getDeltaMovement().y - 0.08, -0.78);

        p.setYRot(bot.yaw);
        p.setYHeadRot(bot.yaw);
        p.setSprinting(true);
        p.setDeltaMovement(vx, vy, vz);
        p.move(MoverType.SELF, new Vec3(vx, vy, vz));
        p.hurtMarked = true;
    }

    private void sendStatus(CommandSender sender) {
        double[] tps = Bukkit.getTPS();
        double mspt = Bukkit.getAverageTickTime();
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        long maxMb = rt.maxMemory() / (1024 * 1024);
        long elapsedSec = startedAtMs == 0L ? 0L : (System.currentTimeMillis() - startedAtMs) / 1000L;

        sender.sendMessage("§6=== Status ServerLoadTest ===");
        sender.sendMessage("§7Bot pemain aktif: §f" + bots.size() + " / " + targetCount);
        sender.sendMessage("§7Total player online (termasuk bot): §f" + Bukkit.getOnlinePlayers().size());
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

        MinecraftServer server = nmsServer != null ? nmsServer : ((CraftServer) Bukkit.getServer()).getServer();
        int removed = 0;
        for (BotAgent bot : bots) {
            try {
                server.getPlayerList().remove(bot.handle);
                removed++;
            } catch (Throwable ignored) {
            }
        }

        bots.clear();
        nmsLevel = null;
        bukkitWorld = null;
        targetCount = 0;
        startedAtMs = 0L;

        if (sender != null) {
            sender.sendMessage("§eSimulasi dihentikan. §f" + removed + " §ebot pemain telah dikeluarkan.");
        }
    }

    private int parsePositiveInt(String raw, int fallback) {
        try {
            int val = Integer.parseInt(raw);
            return val > 0 ? val : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
