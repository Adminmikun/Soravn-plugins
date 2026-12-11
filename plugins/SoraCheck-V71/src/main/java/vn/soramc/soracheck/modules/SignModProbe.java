package vn.soramc.soracheck.modules;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.UserDisconnectEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.nbt.NBTByte;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.nbt.NBTList;
import com.github.retrooper.packetevents.protocol.nbt.NBTString;
import com.github.retrooper.packetevents.protocol.nbt.NBTType;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityTypes;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPong;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUpdateSign;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCloseWindow;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenSignEditor;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPing;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scheduler.BukkitTask;
import vn.soramc.soracheck.SoraCheckPlugin;
import vn.soramc.soracheck.util.AlertManager;
import vn.soramc.soracheck.util.BedrockDetector;
import vn.soramc.soracheck.util.StrikeManager;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Adversarially-Hardened V7 2-Phase Dual-Side Virtual Sign Probe (Paper 26.2 / Leaf 26.2):
 * - Per-Batch Pure 10-Char Hex Fallback Token (zero fixed "__sc" prefix; cannot be spoofed across batches).
 * - Fixed isNearMatch(): removed expectedClean.startsWith(line) so short prefix spoofing NEVER passes.
 * - EarlySignSpoof Guard: tracks phaseTwoSentMs; UPDATE_SIGN arriving before Phase 2 OpenSignEditor -> +50 + neutral kick.
 * - CLIENT_TICK_END PacketCanceller Liveness: counts 20/s CLIENT_TICK_END + PLAYER_ROTATION (works even standing still & up to 1200ms ping).
 * - Selective 1-Batch Drop Re-Probe: re-probes a single dropped batch after 10s -> neutral kick if dropped again while alive.
 * - DoubleCheckMismatch Guard: NEVER silently wipes Round-1 detections if Round-2 returns clean.
 * - ProbeMode.METEOR: "%s" response increments protectedRawKeyCount instead of being silently ignored.
 * - Paper/Leaf 26.2 Clean NBT: sets allow_op_features ONLY on MC 26.3+.
 */
public final class SignModProbe implements PacketListener, Listener {

    private static final int MODS_PER_SIGN = 3; // Line 4 is ALWAYS Vanilla Control Line (gui.done)
    private static final int MAX_GUI_DEFERS = 30;
    private static final int MIN_LIVE_PACKETS_FOR_CANCELLER = 40;
    private static final int MAX_PING_FOR_CANCELLER_MS = 1200;
    private static final int AUTO_AUTH_FALLBACK_ATTEMPTS = 15;
    private static final String CANARY_KEY = "gui.done";

    private final SoraCheckPlugin plugin;
    private final BedrockDetector bedrockDetector;
    private final AlertManager alertManager;
    private final StrikeManager strikeManager;
    private final BrandChannelMonitor brandChannelMonitor;

    private volatile boolean enabled = true;
    private volatile long joinDelayTicks = 60L;
    private volatile long openDelayTicks = 2L;
    private volatile long batchTimeoutTicks = 160L;
    private volatile boolean applyStrike = true;
    private volatile boolean doubleCheckEnabled = true;
    private volatile Map<String, ProbeSpec> bannedMods = new LinkedHashMap<>();
    private volatile Map<String, ProbeSpec> channelCanaries = new LinkedHashMap<>();

    private final Map<UUID, ProbeSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<UUID, BukkitTask> pendingJoinTasks = new ConcurrentHashMap<>();
    private final Set<UUID> waitingForGuiClose = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Set<Integer>> pendingProbePongs = new ConcurrentHashMap<>();

    public SignModProbe(SoraCheckPlugin plugin, BedrockDetector bedrockDetector,
                        AlertManager alertManager, StrikeManager strikeManager,
                        BrandChannelMonitor brandChannelMonitor) {
        this.plugin = plugin;
        this.bedrockDetector = bedrockDetector;
        this.alertManager = alertManager;
        this.strikeManager = strikeManager;
        this.brandChannelMonitor = brandChannelMonitor;
        reload();
    }

    public void reload() {
        var cfg = plugin.getConfig();
        this.enabled = cfg.getBoolean("mod-probe.enabled", true);
        this.joinDelayTicks = Math.max(20L, cfg.getLong("mod-probe.join-delay-ticks", 60L));
        this.openDelayTicks = Math.max(1L, Math.min(10L, cfg.getLong("mod-probe.open-delay-ticks", 2L)));
        this.batchTimeoutTicks = Math.max(60L, cfg.getLong("mod-probe.batch-timeout-ticks", 160L));
        this.applyStrike = cfg.getBoolean("mod-probe.apply-strike", true);
        this.doubleCheckEnabled = cfg.getBoolean("mod-probe.double-check", true);

        Map<String, ProbeSpec> loaded = new LinkedHashMap<>();
        ConfigurationSection sec = cfg.getConfigurationSection("mod-probe.banned-mods");
        if (sec != null) {
            for (String modName : sec.getKeys(false)) {
                String raw = sec.getString(modName);
                if (raw != null && !raw.isBlank()) {
                    loaded.put(modName, parseSpec(modName, raw.trim(), ProbeKind.BANNED_MOD));
                }
            }
        }
        this.bannedMods = loaded;
        if (loaded.isEmpty()) {
            plugin.getLogger().warning("[SignModProbe] mod-probe.banned-mods is EMPTY! No mods will be probed.");
        }

        Map<String, ProbeSpec> canaries = new LinkedHashMap<>();
        ConfigurationSection canSec = cfg.getConfigurationSection("mod-probe.channel-canaries");
        if (canSec != null) {
            for (String channelPrefix : canSec.getKeys(false)) {
                String raw = canSec.getString(channelPrefix);
                if (raw != null && !raw.isBlank()) {
                    String normalizedPrefix = channelPrefix.toLowerCase(Locale.ROOT).trim();
                    canaries.put(normalizedPrefix, parseSpec(normalizedPrefix, raw.trim(), ProbeKind.CHANNEL_CANARY));
                }
            }
        }
        this.channelCanaries = canaries;
    }

    private ProbeSpec parseSpec(String label, String raw, ProbeKind kind) {
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.startsWith("keybind:")) {
            return new ProbeSpec(label, raw.substring("keybind:".length()).trim(), ProbeMode.KEYBIND, kind);
        }
        if (lower.startsWith("meteor:")) {
            return new ProbeSpec(label, raw.substring("meteor:".length()).trim(), ProbeMode.METEOR, kind);
        }
        if (lower.startsWith("translate:")) {
            return new ProbeSpec(label, raw.substring("translate:".length()).trim(), ProbeMode.TRANSLATE, kind);
        }
        return new ProbeSpec(label, raw, ProbeMode.TRANSLATE, kind);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (!enabled) return;
        Player player = event.getPlayer();
        if (player.hasPermission("soracheck.bypass")) {
            plugin.debug("[SignProbe] Skip join probe for " + player.getName() + ": has soracheck.bypass");
            return;
        }
        if (bedrockDetector.isBedrock(player)) {
            plugin.debug("[SignProbe] Skip join probe for " + player.getName() + ": Bedrock player");
            return;
        }

        UUID uuid = player.getUniqueId();
        cancelPendingJoin(uuid);
        BukkitTask task = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            pendingJoinTasks.remove(uuid);
            if (!player.isOnline()) return;
            waitForAuthThenProbe(player, 0);
        }, joinDelayTicks);
        pendingJoinTasks.put(uuid, task);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();
        if (!waitingForGuiClose.remove(uuid)) return;
        ProbeSession session = activeSessions.get(uuid);
        if (session == null || !plugin.isEnabled()) return;
        session.cancelTimers();
        session.deferCount = 0;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (player.isOnline() && activeSessions.get(uuid) == session) {
                sendNextBatchOnMainThread(player, session);
            }
        }, 5L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        ProbeSession session = activeSessions.get(uuid);
        if (session == null || !plugin.isEnabled()) return;

        InFlightBatch inFlight = session.inFlight.getAndSet(null);
        if (inFlight != null) {
            session.cancelTimers();
            session.batches.addFirst(inFlight.batch);
            session.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (player.isOnline() && activeSessions.get(uuid) == session) {
                    sendNextBatchOnMainThread(player, session);
                }
            }, 25L);
        }
    }

    private void waitForAuthThenProbe(Player player, int attempts) {
        if (!player.isOnline() || !plugin.isEnabled()) return;
        UUID uuid = player.getUniqueId();
        if (!plugin.isPlayerAuthenticated(player)) {
            if (attempts == 0) {
                plugin.debug("[SignProbe] Waiting for nLogin auth for " + player.getName()
                        + " (mode=" + plugin.getNLoginHookMode() + ")");
            }
            if ("auto".equals(plugin.getNLoginHookMode()) && attempts >= AUTO_AUTH_FALLBACK_ATTEMPTS) {
                plugin.debug("[SignProbe] nLogin still unauthenticated after " + attempts
                        + " checks for " + player.getName() + " in auto mode -> probing in safe neutral-kick mode");
                probePlayer(player, false, null, false);
                return;
            }
            if (attempts < 156) {
                long delay = attempts < 60 ? 40L : 100L;
                BukkitTask task = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    pendingJoinTasks.remove(uuid);
                    waitForAuthThenProbe(player, attempts + 1);
                }, delay);
                pendingJoinTasks.put(uuid, task);
            }
            return;
        }
        probePlayer(player, false, null, false);
    }

    public void probePlayer(Player player, boolean manual, CommandSender requester) {
        probePlayer(player, manual, requester, false);
    }

    public void probePlayer(Player player, boolean manual, CommandSender requester, boolean forceBypass) {
        if (!enabled && !manual) return;
        if (player == null || !player.isOnline()) return;
        if (bedrockDetector.isBedrock(player)) {
            plugin.debug("[SignProbe] Skip " + player.getName() + ": Bedrock player");
            return;
        }
        if (!manual && !forceBypass && player.hasPermission("soracheck.bypass")) {
            plugin.debug("[SignProbe] Skip " + player.getName() + ": has soracheck.bypass");
            return;
        }

        ClientVersion ver = PacketEvents.getAPI().getPlayerManager().getClientVersion(player);
        if (ver != null && ver != ClientVersion.UNKNOWN && ver.isOlderThan(ClientVersion.V_1_20)) {
            plugin.debug("[SignProbe] Skip " + player.getName() + ": legacy client " + ver.name());
            WatchlistManager wm = plugin.getWatchlistManager();
            if (wm != null && !player.hasPermission("soracheck.bypass")) {
                wm.addToWatchlist(player.getUniqueId(), player.getName(), "Protocol:LegacyClient(" + ver.name() + ")", 15);
            }
            if (manual && requester != null) {
                requester.sendMessage(alertManager.getPrefix() + alertManager.color(
                        "&eBo qua SignProbe cho &f" + player.getName() + " &7(client < 1.20: " + ver.name() + ")."));
            }
            return;
        }

        Map<String, ProbeSpec> mods = this.bannedMods;
        if (mods.isEmpty()) {
            if (manual && requester != null) {
                requester.sendMessage(alertManager.getPrefix() + alertManager.color(
                        "&cDanh sach mod-probe.banned-mods trong config.yml dang rong!"));
            }
            return;
        }

        UUID uuid = player.getUniqueId();
        List<ProbeSpec> queue = new ArrayList<>();

        if (brandChannelMonitor != null && !channelCanaries.isEmpty()) {
            Set<String> registered = brandChannelMonitor.getChannels(uuid);
            if (!registered.isEmpty()) {
                for (var entry : channelCanaries.entrySet()) {
                    String prefix = entry.getKey();
                    for (String ch : registered) {
                        if (ch.startsWith(prefix)) {
                            queue.add(entry.getValue());
                            break;
                        }
                    }
                }
            }
        }

        queue.addAll(mods.values());

        Deque<List<ProbeSpec>> batches = new ArrayDeque<>();
        for (int i = 0; i < queue.size(); i += MODS_PER_SIGN) {
            List<ProbeSpec> chunk = new ArrayList<>(queue.subList(i, Math.min(i + MODS_PER_SIGN, queue.size())));
            chunk.add(new ProbeSpec("__VANILLA_CANARY__", CANARY_KEY, ProbeMode.TRANSLATE, ProbeKind.VANILLA_CANARY));
            batches.add(chunk);
        }

        ProbeSession session = new ProbeSession(uuid, batches, batches.size(),
                manual, requester, forceBypass, this.doubleCheckEnabled, this.applyStrike);
        if (activeSessions.putIfAbsent(uuid, session) != null) {
            if (manual && requester != null) {
                requester.sendMessage(alertManager.getPrefix() + alertManager.color(
                        "&e" + player.getName() + " &7dang duoc quet, vui long doi vai giay."));
            }
            return;
        }
        plugin.debug("[SignProbe] Starting V7 session for " + player.getName()
                + " (batches=" + batches.size()
                + ", clientVer=" + (ver != null ? ver.name() : "NULL")
                + ", serverVer=" + PacketEvents.getAPI().getServerManager().getVersion().name()
                + ", mcVer=" + Bukkit.getMinecraftVersion()
                + ", forceBypass=" + forceBypass + ")");
        sendNextBatchOnMainThread(player, session);
    }

    /**
     * Pure 10-char random hex token per batch (zero fixed "__sc" prefix!).
     */
    public static String newRandomToken() {
        long val = ThreadLocalRandom.current().nextLong(0x1000000000L, 0xFFFFFFFFFFL);
        return Long.toHexString(val);
    }

    public static String newSignNonce() {
        int val = ThreadLocalRandom.current().nextInt(0x100000, 0xFFFFFF);
        return Integer.toHexString(val);
    }

    private static int newProbePingId() {
        // Unique negative range [-1073741824..-536870913] disjoint from Vulcan transaction IDs
        return -(0x40000000 | ThreadLocalRandom.current().nextInt(0x1FFFFFFF));
    }

    public static boolean shouldUseComponentCompound(ServerVersion serverVer, String mcVersion) {
        if (serverVer != null && serverVer != ServerVersion.ERROR) {
            if (serverVer.isNewerThanOrEquals(ServerVersion.V_1_21_5)) {
                return true;
            }
            if (serverVer.isOlderThan(ServerVersion.V_1_21_5)) {
                if (mcVersion != null && mcVersion.startsWith("26.")) {
                    return true;
                }
                return false;
            }
        }
        if (mcVersion != null) {
            if (mcVersion.startsWith("26.")) return true;
            if (mcVersion.startsWith("1.21.")) {
                try {
                    String rest = mcVersion.substring("1.21.".length());
                    int dot = rest.indexOf('.');
                    int minor = Integer.parseInt(dot > 0 ? rest.substring(0, dot) : rest.replaceAll("[^0-9].*", ""));
                    if (minor >= 5) return true;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return false;
    }

    public static boolean needsAllowOpFeatures(String mcVersion) {
        return mcVersion != null && mcVersion.startsWith("26.3");
    }

    private void sendNextBatchOnMainThread(Player player, ProbeSession session) {
        if (!player.isOnline() || !plugin.isEnabled()) {
            cleanupSession(session.uuid, session);
            return;
        }

        InventoryType topType = player.getOpenInventory().getTopInventory().getType();
        if (topType != InventoryType.CRAFTING && topType != InventoryType.CREATIVE) {
            waitingForGuiClose.add(session.uuid);
            session.cancelTimers();
            if (session.deferCount++ < MAX_GUI_DEFERS) {
                long delay = session.deferCount <= 5 ? 40L : 200L;
                session.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin,
                        () -> sendNextBatchOnMainThread(player, session), delay);
                return;
            }
            if (!session.guiDeferAlerted) {
                session.guiDeferAlerted = true;
                alertManager.alert(player.getName(), "SignProbeDeferred",
                        "Giu GUI (&e" + topType.name() + "&f) mo qua lau, tri hoan SignProbe (con "
                                + session.batches.size() + " batch"
                                + (session.confirming ? ", dang cho DoubleCheck" : "") + ")");
                WatchlistManager wm = plugin.getWatchlistManager();
                if (wm != null) {
                    wm.addToWatchlist(player.getUniqueId(), player.getName(), "Probe:GuiDeferStall", 25);
                }
                if (session.manual && session.requester != null) {
                    session.requester.sendMessage(alertManager.getPrefix() + alertManager.color(
                            "&e" + player.getName() + " &7dang giu GUI mo (&f" + topType.name()
                                    + "&7); he thong se tu dong quet tiep ngay khi dong GUI."));
                }
            }
            return;
        }
        waitingForGuiClose.remove(session.uuid);

        List<ProbeSpec> batch = session.batches.pollFirst();
        if (batch == null) {
            finishOrConfirmSession(player, session);
            return;
        }

        Location loc = player.getLocation();
        World world = loc.getWorld();
        if (world == null) {
            finishOrConfirmSession(player, session);
            return;
        }

        Block targetBlock = findSafeBlock(world, loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(),
                session.usedPositions, session.batchSeq++);
        if (targetBlock == null) {
            finishOrConfirmSession(player, session);
            return;
        }

        Vector3i signPos = new Vector3i(targetBlock.getX(), targetBlock.getY(), targetBlock.getZ());
        session.usedPositions.add(signPos);
        BlockData originalData = targetBlock.getBlockData().clone();
        // V7: Fresh pure 10-char random hex token for EVERY batch!
        String batchFallback = newRandomToken();
        String signNonce = newSignNonce();
        int probePingId = newProbePingId();

        InFlightBatch flight = new InFlightBatch(signPos, batch, batchFallback, signNonce, probePingId, world, originalData);
        session.livePacketsDuringBatch.set(0);
        session.inFlight.set(flight);

        session.cancelTimers();
        session.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            InFlightBatch timedOut = session.inFlight.getAndSet(null);
            if (timedOut == null) return;
            if (player.isOnline()) {
                restoreBlock(player, timedOut.world, timedOut.pos, timedOut.originalData);
            }
            int livePackets = session.livePacketsDuringBatch.get();
            WatchlistManager wm = plugin.getWatchlistManager();
            boolean serverHealthy = (wm == null) || wm.passesServerMsptGate();
            boolean clientAlive = player.isOnline() && serverHealthy
                    && (timedOut.pongReceivedBeforeSign
                        || (livePackets >= MIN_LIVE_PACKETS_FOR_CANCELLER && player.getPing() < MAX_PING_FOR_CANCELLER_MS));

            plugin.debug("[SignProbe] TIMEOUT for " + player.getName()
                    + " pos=" + timedOut.pos
                    + " livePackets=" + livePackets
                    + " ping=" + player.getPing()
                    + " serverHealthy=" + serverHealthy
                    + " retried=" + session.retriedCurrentBatch
                    + " confirming=" + session.confirming);

            if (!session.retriedCurrentBatch) {
                session.retriedCurrentBatch = true;
                session.batches.addFirst(timedOut.batch);
            } else {
                session.retriedCurrentBatch = false;
                session.timedOutBatches++;
                if (session.confirming) {
                    session.confirmDropped = true;
                }
                if (clientAlive) {
                    session.intentionalDrops++;
                    if (session.droppedSelectiveBatch == null) {
                        session.droppedSelectiveBatch = timedOut.batch;
                    }
                }
            }
            sendNextBatchOnMainThread(player, session);
        }, batchTimeoutTicks);

        ServerVersion serverVer = PacketEvents.getAPI().getServerManager().getVersion();
        String mcVer = Bukkit.getMinecraftVersion();
        boolean useComponentCompound = shouldUseComponentCompound(serverVer, mcVer);

        NBTCompound frontText = buildSignTextNbt(batch, batchFallback, signNonce, useComponentCompound);
        NBTCompound backText = buildSignTextNbt(batch, batchFallback, signNonce, useComponentCompound);

        NBTCompound rootNbt = new NBTCompound();
        rootNbt.setTag("front_text", frontText);
        rootNbt.setTag("back_text", backText);
        rootNbt.setTag("is_waxed", new NBTByte((byte) 0));
        // Paper/Leaf 26.2 clean NBT: only add allow_op_features on 26.3+
        if (needsAllowOpFeatures(mcVer)) {
            rootNbt.setTag("allow_op_features", new NBTByte((byte) 1));
        }

        try {
            User user = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (user == null) {
                plugin.logErrorRateLimited("sign_null_user", "PacketEvents User is null for " + player.getName(), null);
                session.inFlight.set(null);
                session.cancelTimers();
                finishOrConfirmSession(player, session);
                return;
            }

            WrappedBlockState virtualSignState = SpigotConversionUtil.fromBukkitBlockData(
                    Bukkit.createBlockData(Material.OAK_SIGN));
            WrappedBlockState restoreState = SpigotConversionUtil.fromBukkitBlockData(originalData);

            plugin.debug("[SignProbe] Sending Phase-1 batch#" + session.batchSeq + " to " + player.getName()
                    + " pos=" + signPos + " compoundNbt=" + useComponentCompound
                    + " keys=" + batch.stream().map(s -> s.mode + ":" + s.key).toList());

            user.writePacket(new WrapperPlayServerBlockChange(signPos, virtualSignState));
            user.writePacket(new WrapperPlayServerBlockEntityData(signPos, BlockEntityTypes.SIGN, rootNbt));
            user.flushPackets();

            session.phaseTwoTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!player.isOnline() || session.inFlight.get() != flight) return;
                try {
                    User activeUser = PacketEvents.getAPI().getPlayerManager().getUser(player);
                    if (activeUser == null) return;
                    flight.phaseTwoSentMs = System.currentTimeMillis();
                    activeUser.writePacket(new WrapperPlayServerOpenSignEditor(signPos, true));
                    activeUser.writePacket(new WrapperPlayServerCloseWindow(0));
                    activeUser.writePacket(new WrapperPlayServerBlockChange(signPos, restoreState));
                    activeUser.flushPackets();
                    // Send Vulcan-disjoint Ping 10 ticks later to deterministically detect PacketCanceller
                    session.pingTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                        if (!player.isOnline() || session.inFlight.get() != flight) return;
                        try {
                            User u = PacketEvents.getAPI().getPlayerManager().getUser(player);
                            if (u != null) {
                                Set<Integer> sent = pendingProbePongs.computeIfAbsent(session.uuid, k -> ConcurrentHashMap.newKeySet());
                                if (sent.size() < 32) sent.add(flight.probePingId);
                                u.sendPacketSilently(new WrapperPlayServerPing(flight.probePingId));
                            }
                        } catch (Throwable ignored) {
                        }
                    }, 10L);
                } catch (Throwable t) {
                    plugin.logErrorRateLimited("sign_phase2", "SignModProbe Phase-2 packet send failed for " + player.getName(), t);
                }
            }, openDelayTicks);
        } catch (Throwable t) {
            plugin.logErrorRateLimited("sign_phase1", "SignModProbe Phase-1 packet send failed for " + player.getName(), t);
            session.inFlight.set(null);
            session.cancelTimers();
            restoreBlock(player, world, signPos, originalData);
            finishOrConfirmSession(player, session);
        }
    }

    private NBTCompound buildSignTextNbt(List<ProbeSpec> batch, String fallback, String signNonce, boolean useComponentCompound) {
        NBTCompound side = new NBTCompound();
        if (useComponentCompound) {
            NBTList<NBTCompound> messages = new NBTList<>(NBTType.COMPOUND);
            for (int i = 0; i < 4; i++) {
                NBTCompound line = new NBTCompound();
                if (i < batch.size()) {
                    ProbeSpec spec = batch.get(i);
                    if (spec.kind == ProbeKind.VANILLA_CANARY) {
                        // V7.1 Compound Nonce + Vanilla Canary:
                        // Resolves to "<signNonce>:Done" on legit clients; detects Tweakeroo tweakSignCopy & Litematica signTextPaste!
                        line.setTag("text", new NBTString(signNonce + ":"));
                        NBTList<NBTCompound> extra = new NBTList<>(NBTType.COMPOUND);
                        NBTCompound inner = new NBTCompound();
                        inner.setTag("translate", new NBTString(spec.key));
                        inner.setTag("fallback", new NBTString(fallback));
                        extra.addTag(inner);
                        line.setTag("extra", extra);
                    } else if (spec.mode == ProbeMode.KEYBIND) {
                        line.setTag("keybind", new NBTString(spec.key));
                    } else if (spec.mode == ProbeMode.METEOR) {
                        line.setTag("translate", new NBTString("%s"));
                        NBTList<NBTCompound> withList = new NBTList<>(NBTType.COMPOUND);
                        NBTCompound inner = new NBTCompound();
                        inner.setTag("translate", new NBTString(spec.key));
                        inner.setTag("fallback", new NBTString(fallback));
                        withList.addTag(inner);
                        line.setTag("with", withList);
                    } else {
                        line.setTag("translate", new NBTString(spec.key));
                        line.setTag("fallback", new NBTString(fallback));
                    }
                } else {
                    line.setTag("text", new NBTString(fallback));
                }
                messages.addTag(line);
            }
            side.setTag("messages", messages);
        } else {
            NBTList<NBTString> messages = new NBTList<>(NBTType.STRING);
            for (int i = 0; i < 4; i++) {
                if (i < batch.size()) {
                    ProbeSpec spec = batch.get(i);
                    String escaped = spec.key.replace("\\", "\\\\").replace("\"", "\\\"");
                    if (spec.kind == ProbeKind.VANILLA_CANARY) {
                        messages.addTag(new NBTString("{\"text\":\"" + signNonce + ":\",\"extra\":[{\"translate\":\""
                                + escaped + "\",\"fallback\":\"" + fallback + "\"}]}"));
                    } else if (spec.mode == ProbeMode.KEYBIND) {
                        messages.addTag(new NBTString("{\"keybind\":\"" + escaped + "\"}"));
                    } else if (spec.mode == ProbeMode.METEOR) {
                        messages.addTag(new NBTString("{\"translate\":\"%s\",\"with\":[{\"translate\":\""
                                + escaped + "\",\"fallback\":\"" + fallback + "\"}]}"));
                    } else {
                        messages.addTag(new NBTString("{\"translate\":\"" + escaped + "\",\"fallback\":\"" + fallback + "\"}"));
                    }
                } else {
                    messages.addTag(new NBTString("{\"text\":\"" + fallback + "\"}"));
                }
            }
            side.setTag("messages", messages);
        }
        side.setTag("color", new NBTString("black"));
        side.setTag("has_glowing_text", new NBTByte((byte) 0));
        return side;
    }

    private Block findSafeBlock(World world, int cx, int playerY, int cz, Set<Vector3i> usedPositions, int batchSeq) {
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight() - 1;
        int[] yOffsets = {-4, 4, -3, 3, -5, 5};
        int[] xzOffsets = {0, 1, -1, 2, -2};
        int totalSlots = yOffsets.length * xzOffsets.length * xzOffsets.length;
        int startIdx = Math.floorMod(batchSeq * 7, totalSlots);

        Block fallbackReuse = null;
        for (int step = 0; step < totalSlots; step++) {
            int idx = (startIdx + step) % totalSlots;
            int yIdx = idx / (xzOffsets.length * xzOffsets.length);
            int rem = idx % (xzOffsets.length * xzOffsets.length);
            int dx = xzOffsets[rem / xzOffsets.length];
            int dz = xzOffsets[rem % xzOffsets.length];
            int y = playerY + yOffsets[yIdx];
            if (y < minY || y > maxY || y == playerY || y == playerY + 1) continue;

            Block b = world.getBlockAt(cx + dx, y, cz + dz);
            if (b.getState(false) instanceof TileState) continue;

            Vector3i candidate = new Vector3i(b.getX(), b.getY(), b.getZ());
            if (!usedPositions.contains(candidate)) {
                return b;
            }
            if (fallbackReuse == null) fallbackReuse = b;
        }
        return fallbackReuse;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        var type = event.getPacketType();

        UUID uuid = null;
        Object rawPlayer = event.getPlayer();
        if (rawPlayer instanceof Player bp) {
            uuid = bp.getUniqueId();
        }
        if (uuid == null && event.getUser() != null) {
            uuid = event.getUser().getUUID();
        }
        if (uuid == null) return;

        ProbeSession session = activeSessions.get(uuid);

        if (type == PacketType.Play.Client.PONG) {
            Set<Integer> trackedPongs = pendingProbePongs.get(uuid);
            if (trackedPongs != null && !trackedPongs.isEmpty()) {
                try {
                    WrapperPlayClientPong pong = new WrapperPlayClientPong(event);
                    int pongId = pong.getId();
                    if (trackedPongs.remove(pongId)) {
                        // ALWAYS cancel our own probe PONG even if batch/session already finished (0% leak to Vulcan!)
                        event.setCancelled(true);
                        if (session != null) {
                            InFlightBatch cur = session.inFlight.get();
                            if (cur != null && cur.probePingId == pongId) {
                                cur.pongReceivedBeforeSign = true;
                            }
                        }
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (session != null && session.inFlight.get() != null) {
                session.livePacketsDuringBatch.incrementAndGet();
            }
            return;
        }

        if (session == null) return;

        if (type == PacketType.Play.Client.CLIENT_TICK_END
                || type == PacketType.Play.Client.PLAYER_ROTATION
                || type == PacketType.Play.Client.PLAYER_POSITION
                || type == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION
                || type == PacketType.Play.Client.KEEP_ALIVE) {
            if (session.inFlight.get() != null) {
                session.livePacketsDuringBatch.incrementAndGet();
            }
            return;
        }

        if (type != PacketType.Play.Client.UPDATE_SIGN) return;

        WrapperPlayClientUpdateSign packet;
        try {
            packet = new WrapperPlayClientUpdateSign(event);
        } catch (Throwable t) {
            plugin.logErrorRateLimited("update_sign_decode",
                    "Failed decoding UPDATE_SIGN (verify PacketEvents 2.12.1+ on Paper/Leaf 26.2)", t);
            return;
        }

        Vector3i pos = packet.getBlockPosition();
        InFlightBatch flight = session.inFlight.get();

        if (flight == null || !pos.equals(flight.pos)) {
            if (session.usedPositions.contains(pos)) {
                event.setCancelled(true);
            }
            return;
        }

        if (!session.inFlight.compareAndSet(flight, null)) {
            event.setCancelled(true);
            return;
        }
        event.setCancelled(true);

        if (!plugin.isEnabled()) return;

        boolean earlySpoof = (flight.phaseTwoSentMs == 0L);
        String[] lines = packet.getTextLines();
        UUID finalUuid = uuid;

        Bukkit.getScheduler().runTask(plugin, () -> {
            session.cancelTimers();
            session.retriedCurrentBatch = false;
            Player player = Bukkit.getPlayer(finalUuid);
            if (earlySpoof) {
                session.earlySignSpoof = true;
                plugin.debug("[SignProbe] EARLY SIGN SPOOF detected from "
                        + (player != null ? player.getName() : finalUuid) + " pos=" + pos);
            }
            if (plugin.isDebugEnabled() && player != null) {
                plugin.debug("[SignProbe] RECV UPDATE_SIGN from " + player.getName()
                        + " pos=" + pos + " early=" + earlySpoof + " lines=" + Arrays.toString(lines));
            }
            if (lines != null && flight.batch != null) {
                evaluateBatchResponse(session, player != null ? player.getName() : finalUuid.toString(),
                        flight.batch, lines, flight.fallbackToken, flight.signNonce);
            }
            if (player == null || !player.isOnline()) {
                cleanupSession(finalUuid, session);
                return;
            }
            restoreBlock(player, flight.world, flight.pos, flight.originalData);
            sendNextBatchOnMainThread(player, session);
        });
    }

    /**
     * Evaluates Line 4 compound nonce ("<signNonce>:<gui.done>") first.
     * Returns: 0 = valid, 1 = sign-paste overwrite (Tweakeroo tweakSignCopy / Litematica signTextPaste -> discard entire sign!),
     *          2 = vanilla canary failed (Trouser-Streak / ExploitPreventer kept nonce but blocked gui.done).
     */
    public static int checkControlLineNonce(String line4, String signNonce, String fallback, String canaryKey) {
        String trimmed = line4 == null ? "" : line4.trim();
        String expectedPrefix = signNonce + ":";
        if (!trimmed.startsWith(expectedPrefix)) {
            return 1; // Overwritten by Tweakeroo tweakSignCopy / Litematica signTextPaste -> discard entire sign!
        }
        String suffix = trimmed.substring(expectedPrefix.length()).trim();
        if (suffix.isEmpty() || isNearMatch(suffix, fallback) || suffix.equals(canaryKey)) {
            return 2; // Vanilla canary failed (Trouser-Streak / ExploitPreventer)
        }
        return 0;
    }

    private void evaluateBatchResponse(ProbeSession session, String playerName, List<ProbeSpec> batch,
                                       String[] lines, String fallback, String signNonce) {
        for (int i = 0; i < Math.min(batch.size(), lines.length); i++) {
            ProbeSpec spec = batch.get(i);
            if (spec.kind == ProbeKind.VANILLA_CANARY) {
                boolean allBlank = true;
                for (String l : lines) {
                    if (l != null && !l.trim().isEmpty()) {
                        allBlank = false;
                        break;
                    }
                }
                int status = checkControlLineNonce(lines[i], signNonce, fallback, spec.key);
                if (status == 1 && !allBlank) {
                    session.signPasteIgnoredCount++;
                    plugin.debug("[SignProbe] SignPaste overwrite detected for " + playerName
                            + " (expected prefix '" + signNonce + ":', got '" + lines[i]
                            + "') -> DISCARDED entire sign (0% FP for Tweakeroo tweakSignCopy / Litematica signTextPaste)");
                    return;
                } else if (status == 2 || (status == 1 && allBlank)) {
                    session.vanillaCanaryFailed = true;
                    if (allBlank) session.protectedRawKeyCount++;
                    plugin.debug("[SignProbe] VanillaCanary FAILED for " + playerName + " allBlank=" + allBlank + " line='" + lines[i] + "'");
                }
            }
        }

        for (int i = 0; i < Math.min(batch.size(), lines.length); i++) {
            String line = lines[i] == null ? "" : lines[i].trim();
            ProbeSpec spec = batch.get(i);
            if (spec.kind == ProbeKind.VANILLA_CANARY) continue;

            if (spec.kind == ProbeKind.CHANNEL_CANARY) {
                boolean unresolved = (spec.mode == ProbeMode.KEYBIND)
                        ? (line.isEmpty() || isNearMatch(line, spec.key))
                        : (line.isEmpty() || isNearMatch(line, fallback));
                if (unresolved) {
                    session.failedChannelCanary = spec.label;
                    plugin.debug("[SignProbe] ChannelCanary FAILED for " + playerName + " ch=" + spec.label + " line='" + line + "'");
                }
                continue;
            }

            if (line.isEmpty() || line.startsWith("{\"keybind\"") || line.startsWith("{\"translate\"")) {
                session.protectedRawKeyCount++;
                continue;
            }
            if (spec.mode == ProbeMode.KEYBIND) {
                if (isNearMatch(line, spec.key)) {
                    continue;
                }
                plugin.debug("[SignProbe] MATCH (KEYBIND) " + playerName + " mod=" + spec.label + " line='" + line + "'");
                recordDetection(session, spec, line);
            } else if (spec.mode == ProbeMode.METEOR) {
                if (isNearMatch(line, fallback)) {
                    continue;
                }
                if (line.equals("%s") || line.equals(spec.key)) {
                    session.protectedRawKeyCount++;
                    continue;
                }
                plugin.debug("[SignProbe] MATCH (METEOR) " + playerName + " mod=" + spec.label + " line='" + line + "'");
                recordDetection(session, spec, line);
            } else {
                if (isNearMatch(line, fallback)) {
                    continue;
                }
                if (line.equals(spec.key)) {
                    session.protectedRawKeyCount++;
                    continue;
                }
                plugin.debug("[SignProbe] MATCH (TRANSLATE) " + playerName + " mod=" + spec.label + " line='" + line + "'");
                recordDetection(session, spec, line);
            }
        }
    }

    /**
     * V7 Fix: removed expectedClean.startsWith(line) so a hacked client returning a short prefix
     * (like "__sc" or "a1b2") can NEVER spoof a clean fallback response.
     */
    public static boolean isNearMatch(String line, String expectedClean) {
        if (line == null || expectedClean == null) return false;
        if (line.equals(expectedClean)) return true;
        if (line.contains(expectedClean)) return true;
        if (line.length() <= expectedClean.length() + 2 && line.startsWith(expectedClean)) return true;
        return false;
    }

    private void recordDetection(ProbeSession session, ProbeSpec spec, String evidence) {
        String cleanEv = evidence.length() > 32 ? evidence.substring(0, 32) : evidence;
        if (session.confirming) {
            session.confirmedMods.put(spec.label, cleanEv);
        } else {
            session.candidateMods.put(spec.label, spec);
            session.candidateEvidence.put(spec.label, cleanEv);
        }
    }

    private void finishOrConfirmSession(Player player, ProbeSession session) {
        // V7: Selective 1-batch drop targeted re-probe after 10s (200 ticks)
        if (!session.confirming && !session.selectiveReprobeDone
                && session.intentionalDrops == 1 && session.droppedSelectiveBatch != null) {
            session.selectiveReprobeDone = true;
            session.batches.add(session.droppedSelectiveBatch);
            session.cancelTimers();
            plugin.debug("[SignProbe] Scheduling 10s selective-drop re-probe for " + player.getName());
            session.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (player.isOnline() && activeSessions.get(session.uuid) == session) {
                    sendNextBatchOnMainThread(player, session);
                }
            }, 200L);
            return;
        }

        if (!session.confirming && session.doubleCheck && !session.candidateMods.isEmpty()) {
            session.confirming = true;
            List<ProbeSpec> toConfirm = new ArrayList<>(session.candidateMods.values());
            for (int i = 0; i < toConfirm.size(); i += MODS_PER_SIGN) {
                List<ProbeSpec> chunk = new ArrayList<>(toConfirm.subList(i, Math.min(i + MODS_PER_SIGN, toConfirm.size())));
                chunk.add(new ProbeSpec("__VANILLA_CANARY__", CANARY_KEY, ProbeMode.TRANSLATE, ProbeKind.VANILLA_CANARY));
                session.batches.add(chunk);
            }
            session.cancelTimers();
            session.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (player.isOnline() && activeSessions.get(session.uuid) == session) {
                    sendNextBatchOnMainThread(player, session);
                }
            }, 15L);
            return;
        }

        cleanupSession(session.uuid, session);

        WatchlistManager wm = plugin.getWatchlistManager();
        boolean tamperNeutralKick = false;
        String tamperReason = null;

        if (session.earlySignSpoof) {
            alertManager.alert(player.getName(), "EarlySignSpoof",
                    "Client gui UPDATE_SIGN truoc khi server gui OpenSignEditor (gia mao goi tin quet)", false);
            if (wm != null) wm.addToWatchlist(player.getUniqueId(), player.getName(), "Probe:EarlySignSpoof", 50);
            tamperNeutralKick = true;
            tamperReason = "Gia mao goi tin UPDATE_SIGN (EarlySignSpoof)";
        }
        if (session.vanillaCanaryFailed) {
            alertManager.alert(player.getName(), "AntiSignProbe",
                    "Client gia mao/chan phan hoi SignProbe (Canary gui.done that bai)", false);
            if (wm != null) wm.addToWatchlist(player.getUniqueId(), player.getName(), "Probe:AntiSignProbe", 35);
            tamperNeutralKick = true;
            tamperReason = "Chan/gia mao SignProbe (VanillaCanary gui.done)";
        }
        if (session.failedChannelCanary != null) {
            alertManager.alert(player.getName(), "AntiDetect",
                    "Client dang ky kenh &e" + session.failedChannelCanary + " &7nhung chan giai ma key (nghi van ExploitPreventer/OpSec)");
            if (wm != null) wm.addToWatchlist(player.getUniqueId(), player.getName(), "Probe:ChannelCanary", 40);
            tamperNeutralKick = true;
            tamperReason = "Mod chong quet (ExploitPreventer/OpSec tren kenh " + session.failedChannelCanary + ")";
        }
        if (session.intentionalDrops >= 2 || (session.intentionalDrops > 0 && session.timedOutBatches == session.totalBatches)) {
            alertManager.alert(player.getName(), "PacketCanceller",
                    "Client van gui CLIENT_TICK_END/packet binh thuong nhung drop " + session.intentionalDrops
                            + "/" + session.totalBatches + " batch UPDATE_SIGN (nghi van PacketCanceller)", false);
            if (wm != null) wm.addToWatchlist(player.getUniqueId(), player.getName(), "Probe:PacketCanceller", 45);
            tamperNeutralKick = true;
            tamperReason = "Chan goi tin UPDATE_SIGN (PacketCanceller)";
        } else if (session.timedOutBatches > 0) {
            alertManager.alert(player.getName(), "SignProbeTimeout",
                    "Client khong tra loi " + session.timedOutBatches + "/" + session.totalBatches + " batch SignProbe (nghi van SelectiveDrop/Lag)");
            if (wm != null) wm.addToWatchlist(player.getUniqueId(), player.getName(), "Probe:SelectiveDrop", 20);
        }
        if (session.protectedRawKeyCount >= 2) {
            alertManager.alert(player.getName(), "ProtectedClient",
                    "Client tra raw/empty/JSON cho " + session.protectedRawKeyCount + " probe (nghi van mod chong quet)", false);
            if (wm != null) wm.addToWatchlist(player.getUniqueId(), player.getName(), "Probe:ProtectedClient", 30);
            tamperNeutralKick = true;
            tamperReason = "Mod chong quet SignProbe (ProtectedClient)";
        }

        // V7 Fix: ALWAYS alert & watchlist if Round 1 caught banned mods and Round 2 failed to confirm!
        if (session.doubleCheck && !session.candidateMods.isEmpty() && session.confirmedMods.isEmpty()) {
            String r1Mods = String.join(", ", session.candidateMods.keySet());
            alertManager.alert(player.getName(), "DoubleCheckMismatch",
                    "Vong 1 bat duoc &c" + r1Mods + " &7nhung Vong 2 khong xac nhan (nghi van spoof/toggle nhanh) -> Watchlist (+45)", false);
            if (wm != null) wm.addToWatchlist(player.getUniqueId(), player.getName(), "Probe:DoubleCheckMismatch", 45);
            if (session.manual && session.requester != null) {
                session.requester.sendMessage(alertManager.getPrefix() + alertManager.color(
                        "&e" + player.getName() + " &7bat duoc o Vong 1 (&c" + r1Mods
                                + "&7) nhung Vong 2 lech ket qua -> da dua vao Watchlist!"));
            }
        }

        Map<String, String> finalDetected = session.doubleCheck ? session.confirmedMods : session.candidateEvidence;
        if (finalDetected.isEmpty()) {
            if (tamperNeutralKick && wm != null && wm.isNeutralKickOnTamper()
                    && (session.forceBypass || !player.hasPermission("soracheck.bypass"))) {
                player.kickPlayer(alertManager.color(
                        "&c&l[SoraMC] PHAT HIEN CHAN/GIA MAO GOI TIN KIEM TRA\n"
                                + "&7Ly do: &e" + tamperReason + "\n"
                                + "&fVui long tat mod chan goi tin/chong quet truoc khi vao lai!"));
            }
            if (session.manual && session.requester != null && session.candidateMods.isEmpty()) {
                session.requester.sendMessage(alertManager.getPrefix() + alertManager.color(
                        "&a" + player.getName() + " &7khong phat hien mod cam qua SignProbe."
                                + (session.timedOutBatches > 0 ? " &e(Timeout: " + session.timedOutBatches + "/" + session.totalBatches + ")" : "") + (session.signPasteIgnoredCount > 0 ? " &7(Bo qua " + session.signPasteIgnoredCount + " bien do SignPaste)" : "")));
            }
            return;
        }

        String modsJoined = String.join(", ", finalDetected.keySet());
        List<String> evParts = new ArrayList<>();
        for (var e : finalDetected.entrySet()) {
            evParts.add(e.getKey() + "=\"" + e.getValue() + "\"");
        }
        String evidenceSummary = String.join("; ", evParts);

        if (session.manual && session.requester != null) {
            session.requester.sendMessage(alertManager.getPrefix() + alertManager.color(
                    "&cPhat hien mod cam tren &f" + player.getName() + "&c: &e" + modsJoined
                            + " &8[" + evidenceSummary + "]"));
        }

        boolean canPunish = session.applyStrike && (session.forceBypass || !player.hasPermission("soracheck.bypass"));
        if (canPunish) {
            if (!plugin.isPlayerAuthenticated(player)) {
                alertManager.alert(player.getName(), "SignModProbe",
                        "Phat hien mod cam truoc nLogin (kick trung tinh, chua cong strike): &c" + modsJoined, false);
                player.kickPlayer(alertManager.color(
                        "&c&l[SoraMC] PHAT HIEN MOD CAM\n"
                                + "&fVui long go bo: &c" + modsJoined + " &ftruoc khi vao server!"));
                return;
            }
            strikeManager.recordStrike(player, "SignModProbe", modsJoined, "Evidence: " + evidenceSummary, session.forceBypass);
        } else {
            alertManager.alert(player.getName(), "SignModProbe",
                    "Phat hien mod cam (chi canh bao/bypass): &c" + modsJoined + " &8[" + evidenceSummary + "]", false);
        }
    }

    private void restoreBlock(Player player, World signWorld, Vector3i pos, BlockData originalData) {
        if (player == null || !player.isOnline() || pos == null || originalData == null) return;
        if (signWorld == null || !player.getWorld().equals(signWorld)) return;
        Location pLoc = player.getLocation();
        double dx = pLoc.getX() - pos.getX();
        double dz = pLoc.getZ() - pos.getZ();
        if ((dx * dx + dz * dz) > 64.0 * 64.0) return;

        try {
            WrappedBlockState origState = SpigotConversionUtil.fromBukkitBlockData(originalData);
            PacketEvents.getAPI().getPlayerManager().sendPacket(player, new WrapperPlayServerBlockChange(pos, origState));
        } catch (Throwable t) {
            plugin.logErrorRateLimited("sign_restore", "Failed restoring virtual sign block", t);
        }
    }

    private void cancelPendingJoin(UUID uuid) {
        BukkitTask task = pendingJoinTasks.remove(uuid);
        if (task != null) task.cancel();
    }

    private void cleanupSession(UUID uuid, ProbeSession session) {
        activeSessions.remove(uuid, session);
        waitingForGuiClose.remove(uuid);
        session.cancelTimers();
    }

    @Override
    public void onUserDisconnect(UserDisconnectEvent event) {
        User user = event.getUser();
        if (user == null) return;
        UUID uuid = user.getUUID();
        if (uuid == null || !plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> onPlayerQuit(uuid));
    }

    public void onPlayerQuit(UUID uuid) {
        cancelPendingJoin(uuid);
        waitingForGuiClose.remove(uuid);
        pendingProbePongs.remove(uuid);
        ProbeSession session = activeSessions.remove(uuid);
        if (session != null) {
            session.cancelTimers();
            if (session.confirming && !session.candidateMods.isEmpty() && session.confirmedMods.isEmpty()) {
                Player p = Bukkit.getPlayer(uuid);
                String name = p != null ? p.getName() : uuid.toString().substring(0, 8);
                String r1Mods = String.join(", ", session.candidateMods.keySet());
                alertManager.alert(name, "DoubleCheckQuit",
                        "Thoat server ngay trong Vong 2 DoubleCheck sau khi Vong 1 bat: &c" + r1Mods);
                WatchlistManager wm = plugin.getWatchlistManager();
                if (wm != null) wm.addToWatchlist(uuid, name, "Probe:DoubleCheckQuit", 40);
            }
        }
    }

    public void shutdown() {
        for (BukkitTask t : pendingJoinTasks.values()) t.cancel();
        pendingJoinTasks.clear();
        waitingForGuiClose.clear();
        pendingProbePongs.clear();
        for (ProbeSession s : activeSessions.values()) {
            s.cancelTimers();
            InFlightBatch flight = s.inFlight.getAndSet(null);
            Player p = Bukkit.getPlayer(s.uuid);
            if (flight != null && p != null && p.isOnline()) {
                restoreBlock(p, flight.world, flight.pos, flight.originalData);
            }
        }
        activeSessions.clear();
    }

    private enum ProbeMode { TRANSLATE, KEYBIND, METEOR }

    private enum ProbeKind { VANILLA_CANARY, CHANNEL_CANARY, BANNED_MOD }

    private record ProbeSpec(String label, String key, ProbeMode mode, ProbeKind kind) {}

    private static final class InFlightBatch {
        final Vector3i pos;
        final List<ProbeSpec> batch;
        final String fallbackToken;
        final String signNonce;
        final int probePingId;
        final World world;
        final BlockData originalData;
        volatile long phaseTwoSentMs = 0L;
        volatile boolean pongReceivedBeforeSign = false;

        InFlightBatch(Vector3i pos, List<ProbeSpec> batch, String fallbackToken,
                      String signNonce, int probePingId, World world, BlockData originalData) {
            this.pos = pos;
            this.batch = batch;
            this.fallbackToken = fallbackToken;
            this.signNonce = signNonce;
            this.probePingId = probePingId;
            this.world = world;
            this.originalData = originalData;
        }
    }

    private static final class ProbeSession {
        final UUID uuid;
        final Deque<List<ProbeSpec>> batches;
        final int totalBatches;
        final boolean manual;
        final CommandSender requester;
        final boolean forceBypass;
        final boolean doubleCheck;
        final boolean applyStrike;

        final Map<String, ProbeSpec> candidateMods = new LinkedHashMap<>();
        final Map<String, String> candidateEvidence = new LinkedHashMap<>();
        final Map<String, String> confirmedMods = new LinkedHashMap<>();
        final Set<Vector3i> usedPositions = ConcurrentHashMap.newKeySet();
        final AtomicReference<InFlightBatch> inFlight = new AtomicReference<>();
        final AtomicInteger livePacketsDuringBatch = new AtomicInteger(0);

        volatile BukkitTask timeoutTask;
        volatile BukkitTask phaseTwoTask;
        volatile BukkitTask pingTask;
        int signPasteIgnoredCount = 0;
        int batchSeq = 0;
        int deferCount = 0;
        int timedOutBatches = 0;
        int intentionalDrops = 0;
        int protectedRawKeyCount = 0;
        boolean retriedCurrentBatch = false;
        boolean confirming = false;
        boolean confirmDropped = false;
        boolean selectiveReprobeDone = false;
        List<ProbeSpec> droppedSelectiveBatch = null;
        boolean earlySignSpoof = false;
        boolean guiDeferAlerted = false;
        boolean vanillaCanaryFailed = false;
        String failedChannelCanary = null;

        ProbeSession(UUID uuid, Deque<List<ProbeSpec>> batches,
                     int totalBatches, boolean manual, CommandSender requester,
                     boolean forceBypass, boolean doubleCheck, boolean applyStrike) {
            this.uuid = uuid;
            this.batches = batches;
            this.totalBatches = totalBatches;
            this.manual = manual;
            this.requester = requester;
            this.forceBypass = forceBypass;
            this.doubleCheck = doubleCheck;
            this.applyStrike = applyStrike;
        }

        void cancelTimers() {
            BukkitTask t = this.timeoutTask;
            if (t != null) {
                t.cancel();
                this.timeoutTask = null;
            }
            BukkitTask p2 = this.phaseTwoTask;
            if (p2 != null) {
                p2.cancel();
                this.phaseTwoTask = null;
            }
            BukkitTask pt = this.pingTask;
            if (pt != null) {
                pt.cancel();
                this.pingTask = null;
            }
        }
    }
}
