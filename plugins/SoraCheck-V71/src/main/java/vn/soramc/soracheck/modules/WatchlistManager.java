package vn.soramc.soracheck.modules;

import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.plugin.EventExecutor;
import vn.soramc.soracheck.SoraCheckPlugin;
import vn.soramc.soracheck.util.AlertManager;
import vn.soramc.soracheck.util.BedrockDetector;
import vn.soramc.soracheck.util.StrikeManager;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 24/7 Automated Watchlist & Async-Safe Multi-Axis Convergence Engine (V7).
 * - Multi-axis category splitting (Combat:AutoTotem, Combat:SilentAim, Combat:MaceSwap, Vulcan:aim, Probe, Spoof, Protocol, Mining)
 * - EliteMobs Grace strictly requires PDC namespace "elitemobs" AND clears immediately on PvP hit.
 * - Blink BurstFreeze anti-abuse cap: max 2 freezes per 60s; 3rd+ denies freeze and flags Protocol:RepeatedPacketBurst (+20).
 * - Dynamic Re-Probe: newly enrolled Combat/Mining/Vulcan players trigger a targeted SignModProbe (15-min cooldown).
 * - Auto-enrolls Vulcan clean checks (aim/killaura/autototem/criticals) at VL >= 5.
 */
public final class WatchlistManager implements PacketListener, Listener {

    private static final long PACKET_BURST_WINDOW_NS = 10_000_000L; // 10ms
    private static final long PACKET_BURST_FREEZE_MS = 5_000L;      // 5s freeze on TCP burst
    private static final long BURST_CAP_WINDOW_MS = 60_000L;        // Max 2 freezes per 60s
    private static final int MAX_BURST_FREEZES_PER_MIN = 4;
    private static final long ELITEMOB_GRACE_MS = 4_000L;
    private static final long DYNAMIC_REPROBE_COOLDOWN_MS = 15L * 60_000L;
    private static final int MSPT_WINDOW_TICKS = 20;

    private final SoraCheckPlugin plugin;
    private final BedrockDetector bedrockDetector;
    private final AlertManager alertManager;
    private final StrikeManager strikeManager;

    private volatile boolean enabled = true;
    private volatile long watchlistTtlMs = 4L * 3600_000L;
    private volatile long scoreDecayMs = 15L * 60_000L;
    private volatile long maxSingleTickNs = 65_000_000L;
    private volatile long maxAvgTickNs = 46_000_000L;
    private volatile int pingSensitiveCapMs = 180;
    private volatile int highPriorityScoreThreshold = 60;
    private volatile int autoEnrollVulcanVl = 5;
    private volatile boolean neutralKickOnTamper = true;
    private volatile boolean autoKickOnExtremeRisk = false;
    private volatile int autoKickScoreThreshold = 100;

    private volatile Set<String> pingSensitiveChecks = Set.of("reach", "autoclicker");
    private volatile Set<String> protocolCleanChecks = Set.of("aim", "killaura", "autototem", "criticals");
    private volatile Set<String> excludedSubcheckTokens = Set.of(
            "inventory", "window", "scaffold", "fastplace", "blockplace",
            "timer", "fly", "flight", "speed", "velocity", "groundspoof"
    );

    private final Map<UUID, WatchEntry> watchlist = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastEliteMobCombat = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastDynamicReprobeMs = new ConcurrentHashMap<>();

    private volatile boolean vulcanHooked = false;
    private volatile long lastVulcanErrWarnMs = 0L;
    private MethodHandle mhGetPlayer;
    private MethodHandle mhGetCheck;
    private MethodHandle mhCheckName;
    private MethodHandle mhCheckType;
    private MethodHandle mhCheckVl;

    public WatchlistManager(SoraCheckPlugin plugin, BedrockDetector bedrockDetector,
                            AlertManager alertManager, StrikeManager strikeManager) {
        this.plugin = plugin;
        this.bedrockDetector = bedrockDetector;
        this.alertManager = alertManager;
        this.strikeManager = strikeManager;
        reload();
        initVulcanHook();
    }

    public void reload() {
        var cfg = plugin.getConfig();
        this.enabled = cfg.getBoolean("watchlist.enabled", true);
        this.watchlistTtlMs = cfg.getLong("watchlist.ttl-hours", 4L) * 3600_000L;
        this.scoreDecayMs = cfg.getLong("watchlist.score-decay-minutes", 15L) * 60_000L;
        this.maxSingleTickNs = cfg.getLong("watchlist.lag-gate.max-single-tick-ms", 65L) * 1_000_000L;
        this.maxAvgTickNs = cfg.getLong("watchlist.lag-gate.max-avg-mspt-ms", 46L) * 1_000_000L;
        this.pingSensitiveCapMs = cfg.getInt("watchlist.lag-gate.ping-sensitive-max-ms", 180);
        this.highPriorityScoreThreshold = cfg.getInt("watchlist.high-priority-score", 60);
        this.autoEnrollVulcanVl = Math.max(3, cfg.getInt("watchlist.auto-enroll-vulcan-vl", 5));
        this.neutralKickOnTamper = cfg.getBoolean("watchlist.neutral-kick-on-tamper", true);
        this.autoKickOnExtremeRisk = cfg.getBoolean("watchlist.auto-kick-on-extreme-risk", false);
        this.autoKickScoreThreshold = cfg.getInt("watchlist.auto-kick-score", 100);

        Set<String> pingList = loadLowerSet(cfg.getStringList("watchlist.ping-sensitive-checks"));
        if (!pingList.isEmpty()) this.pingSensitiveChecks = pingList;

        Set<String> cleanList = loadLowerSet(cfg.getStringList("watchlist.protocol-clean-checks"));
        if (!cleanList.isEmpty()) this.protocolCleanChecks = cleanList;

        Set<String> excluded = loadLowerSet(cfg.getStringList("watchlist.excluded-vulcan-checks"));
        if (!excluded.isEmpty()) this.excludedSubcheckTokens = excluded;
    }

    private Set<String> loadLowerSet(List<String> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptySet();
        Set<String> set = new HashSet<>();
        for (String s : raw) {
            if (s != null && !s.isBlank()) set.add(s.toLowerCase(Locale.ROOT).replace(" ", "").trim());
        }
        return set;
    }

    @SuppressWarnings("unchecked")
    private void initVulcanHook() {
        if (Bukkit.getPluginManager().getPlugin("Vulcan") == null) return;
        try {
            Class<? extends Event> flagEventClass = (Class<? extends Event>)
                    Class.forName("me.frep.vulcan.api.event.VulcanFlagEvent");
            Class<?> checkClass = Class.forName("me.frep.vulcan.api.check.Check");

            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            this.mhGetPlayer = lookup.findVirtual(flagEventClass, "getPlayer", MethodType.methodType(Player.class));
            this.mhGetCheck = lookup.findVirtual(flagEventClass, "getCheck", MethodType.methodType(checkClass));
            this.mhCheckName = lookup.findVirtual(checkClass, "getName", MethodType.methodType(String.class));
            this.mhCheckType = lookup.findVirtual(checkClass, "getType", MethodType.methodType(char.class));
            this.mhCheckVl = lookup.findVirtual(checkClass, "getVl", MethodType.methodType(int.class));

            EventExecutor executor = (listener, event) -> {
                if (flagEventClass.isInstance(event)) {
                    handleVulcanFlag(event);
                }
            };
            Bukkit.getPluginManager().registerEvent(flagEventClass, this, EventPriority.MONITOR, executor, plugin, true);
            this.vulcanHooked = true;
            plugin.getLogger().info("SoraCheck hooked VulcanFlagEvent via MethodHandle (Async-Safe, Auto-Enroll VL>=" + autoEnrollVulcanVl + ").");
        } catch (Throwable t) {
            this.vulcanHooked = false;
            plugin.getLogger().warning("Vulcan detected but VulcanFlagEvent hook unavailable (fail-fast): " + t.getMessage());
        }
    }

    public boolean isVulcanHooked() {
        return vulcanHooked;
    }

    public boolean isNeutralKickOnTamper() {
        return neutralKickOnTamper;
    }

    public void addToWatchlist(UUID uuid, String playerName, String signalTag, int initialWeight) {
        if (!enabled || uuid == null) return;
        if (plugin.hasBypassCached(uuid)) return;
        long now = System.currentTimeMillis();

        WatchEntry entry = watchlist.compute(uuid, (k, existing) -> {
            if (existing == null || existing.isExpired(now, watchlistTtlMs)) {
                return new WatchEntry(playerName, now);
            }
            existing.touch(playerName, now);
            return existing;
        });

        boolean sticky = isStickySignal(signalTag);
        boolean isNewSignal = entry.addSignal(signalTag, signalTag, initialWeight, now, scoreDecayMs, watchlistTtlMs, sticky);
        int score = entry.getRiskScore(now, scoreDecayMs, watchlistTtlMs);
        if (isNewSignal && score >= highPriorityScoreThreshold) {
            maybeEmitHighPriorityBundle(uuid, entry, now);
        }
        if (isNewSignal && score >= 45 && (signalTag.startsWith("Mining:") || signalTag.startsWith("Combat:"))) {
            maybeTriggerDynamicReprobe(uuid, now);
        }
        maybeEscalate(uuid, entry, now, score);
    }

    private void maybeTriggerDynamicReprobe(UUID uuid, long now) {
        SignModProbe probe = plugin.getSignModProbe();
        if (probe == null || !plugin.isEnabled()) return;
        Long last = lastDynamicReprobeMs.get(uuid);
        if (last != null && (now - last) < DYNAMIC_REPROBE_COOLDOWN_MS) return;
        lastDynamicReprobeMs.put(uuid, now);

        Runnable task = () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null && p.isOnline() && !p.hasPermission("soracheck.bypass") && !bedrockDetector.isBedrock(p)) {
                plugin.debug("[Watchlist] Triggering dynamic SignModProbe re-check for " + p.getName());
                probe.probePlayer(p, false, null, false);
            }
        };
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    private boolean isStickySignal(String tag) {
        if (tag == null) return false;
        return tag.startsWith("Probe:") || tag.startsWith("Spoof:")
                || tag.startsWith("Protocol:") || tag.startsWith("Mining:")
                || tag.startsWith("Combat:");
    }

    public boolean isWatchlisted(UUID uuid) {
        if (!enabled || uuid == null) return false;
        WatchEntry entry = watchlist.get(uuid);
        if (entry == null) return false;
        if (entry.isExpired(System.currentTimeMillis(), watchlistTtlMs)) {
            watchlist.remove(uuid);
            return false;
        }
        return true;
    }

    public WatchEntry getEntry(UUID uuid) {
        if (uuid == null) return null;
        WatchEntry entry = watchlist.get(uuid);
        if (entry != null && entry.isExpired(System.currentTimeMillis(), watchlistTtlMs)) {
            watchlist.remove(uuid);
            return null;
        }
        return entry;
    }

    public Map<UUID, WatchEntry> getActiveWatchlistSnapshot() {
        long now = System.currentTimeMillis();
        watchlist.entrySet().removeIf(e -> e.getValue().isExpired(now, watchlistTtlMs));
        return Collections.unmodifiableMap(watchlist);
    }

    @org.bukkit.event.EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (!enabled) return;
        if (!(event.getDamager() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();
        Entity victim = event.getEntity();

        // V7 Fix: immediately clear EliteMobs grace on any PvP hit so attackers cannot gain KillAura immunity!
        if (victim instanceof Player) {
            lastEliteMobCombat.remove(uuid);
            return;
        }
        if (plugin.hasBypassCached(uuid)) return;

        // V7 Fix: strictly require PDC namespace "elitemobs" (not arbitrary NameTag!)
        if (isGenuineEliteMob(victim)) {
            lastEliteMobCombat.put(uuid, System.currentTimeMillis());
        }
    }

    private boolean isGenuineEliteMob(Entity entity) {
        try {
            for (NamespacedKey key : entity.getPersistentDataContainer().getKeys()) {
                if ("elitemobs".equalsIgnoreCase(key.getNamespace())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!enabled) return;
        var type = event.getPacketType();
        if (type != PacketType.Play.Client.PLAYER_POSITION
                && type != PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) {
            return;
        }
        UUID uuid = null;
        if (event.getPlayer() instanceof Player bp) {
            uuid = bp.getUniqueId();
        } else if (event.getUser() != null) {
            uuid = event.getUser().getUUID();
        }
        if (uuid == null) return;
        WatchEntry entry = watchlist.get(uuid);
        if (entry == null) return;

        long nowNs = System.nanoTime();
        long nowMs = System.currentTimeMillis();
        boolean repeatedBurstAbuse = entry.recordMovementPacket(nowNs, nowMs);
        if (repeatedBurstAbuse && passesServerMsptGate()) {
            addToWatchlist(uuid, entry.getPlayerName(), "Protocol:RepeatedPacketBurst", 20);
        }
    }

    private void handleVulcanFlag(Event event) {
        if (!enabled || !vulcanHooked) return;
        try {
            Player player = (Player) mhGetPlayer.invoke(event);
            if (player == null) return;
            UUID uuid = player.getUniqueId();
            if (plugin.hasBypassCached(uuid) || bedrockDetector.isBedrock(uuid)) return;

            Object check = mhGetCheck.invoke(event);
            if (check == null) return;
            String checkName = (String) mhCheckName.invoke(check);
            char checkType = (char) mhCheckType.invoke(check);
            int vl = (int) mhCheckVl.invoke(check);
            if (checkName == null) return;

            String lower = checkName.toLowerCase(Locale.ROOT).replace(" ", "");
            String subcheckKey = lower + ":" + Character.toLowerCase(checkType);
            for (String excluded : excludedSubcheckTokens) {
                if (lower.contains(excluded) || subcheckKey.equals(excluded)) return;
            }

            boolean isPingSensitive = pingSensitiveChecks.contains(lower);
            boolean isProtocolClean = protocolCleanChecks.contains(lower);
            if (!isPingSensitive && !isProtocolClean) return;

            if (!passesServerMsptGate()) return;

            long now = System.currentTimeMillis();
            WatchEntry entry = getEntry(uuid);
            boolean newlyEnrolled = false;
            if (entry == null) {
                if (!isProtocolClean || vl < autoEnrollVulcanVl) {
                    return;
                }
                entry = watchlist.compute(uuid, (k, existing) -> {
                    if (existing == null || existing.isExpired(now, watchlistTtlMs)) {
                        return new WatchEntry(player.getName(), now);
                    }
                    existing.touch(player.getName(), now);
                    return existing;
                });
                newlyEnrolled = true;
                plugin.debug("[Watchlist] Auto-enrolled " + player.getName() + " via Vulcan "
                        + checkName + "(" + checkType + ") VL=" + vl);
            }

            Long lastPve = lastEliteMobCombat.get(uuid);
            if (lastPve != null && (now - lastPve) < ELITEMOB_GRACE_MS) return;

            int ping = player.getPing();
            boolean burstFrozen = entry.isBurstFrozen(now);
            if (isPingSensitive && (ping > pingSensitiveCapMs || burstFrozen)) {
                return;
            }

            int weight = isProtocolClean ? 14 : 8;
            String dedupKey = "Vulcan:" + lower + "(" + checkType + ")";
            String tag = "Vulcan:" + checkName + "(" + checkType + ") VL=" + vl;
            entry.addSignal(dedupKey, tag, weight, now, scoreDecayMs, watchlistTtlMs, false);

            if (newlyEnrolled) {
                maybeTriggerDynamicReprobe(uuid, now);
            }

            int score = entry.getRiskScore(now, scoreDecayMs, watchlistTtlMs);
            if (score >= highPriorityScoreThreshold) {
                maybeEmitHighPriorityBundle(uuid, entry, now);
            }
            maybeEscalate(uuid, entry, now, score);
        } catch (Throwable t) {
            long now = System.currentTimeMillis();
            if (now - lastVulcanErrWarnMs > 60_000L) {
                lastVulcanErrWarnMs = now;
                plugin.getLogger().warning("WatchlistManager VulcanFlagEvent error: " + t.getMessage());
            }
        }
    }

    private void maybeEscalate(UUID uuid, WatchEntry entry, long now, int score) {
        if (!autoKickOnExtremeRisk) return;
        if (score < autoKickScoreThreshold) return;
        if (entry.getDistinctCategoryCount(now, scoreDecayMs, watchlistTtlMs) < 3) return;

        Runnable escalateTask = () -> {
            Player online = Bukkit.getPlayer(uuid);
            if (online == null || !online.isOnline() || online.hasPermission("soracheck.bypass")) return;
            if (!plugin.isPlayerAuthenticated(online)) return;
            WatchEntry live = watchlist.remove(uuid);
            if (live == null) return;
            long ts = System.currentTimeMillis();
            int liveScore = live.getRiskScore(ts, scoreDecayMs, watchlistTtlMs);
            alertManager.alert(online.getName(), "WatchlistEscalation",
                    "Hoi tu >=3 tin hieu doc lap (Risk=" + liveScore + ") -> Auto-Kick canh bao", false);
            strikeManager.recordStrike(online, "Watchlist", "Suspicious Client (" + live.getPrimaryReason() + ")",
                    "Risk=" + liveScore + " | Signals: " + live.formatRecentSignals(ts, scoreDecayMs, watchlistTtlMs));
        };
        if (Bukkit.isPrimaryThread()) {
            escalateTask.run();
        } else if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, escalateTask);
        }
    }

    public boolean passesServerMsptGate() {
        try {
            long[] ticks = Bukkit.getTickTimes();
            return evaluateMsptWindow(ticks, maxSingleTickNs, maxAvgTickNs);
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static boolean evaluateMsptWindow(long[] ticks, long maxSingleNs, long maxAvgNs) {
        if (ticks == null || ticks.length == 0) return true;
        int limit = Math.min(ticks.length, MSPT_WINDOW_TICKS);
        long sum = 0L;
        int valid = 0;
        int spikes = 0;
        for (int i = 0; i < limit; i++) {
            long t = ticks[i];
            if (t <= 0L) continue;
            if (t > maxSingleNs) {
                spikes++;
                if (spikes > 1) return false;
            }
            sum += t;
            valid++;
        }
        if (valid == 0) return true;
        return (sum / valid) <= maxAvgNs;
    }

    public double getRecentAvgMspt() {
        try {
            long[] ticks = Bukkit.getTickTimes();
            if (ticks == null || ticks.length == 0) return 0.0;
            int limit = Math.min(ticks.length, MSPT_WINDOW_TICKS);
            long sum = 0L;
            int valid = 0;
            for (int i = 0; i < limit; i++) {
                if (ticks[i] > 0L) {
                    sum += ticks[i];
                    valid++;
                }
            }
            return valid == 0 ? 0.0 : (sum / (double) valid) / 1_000_000.0;
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    private void maybeEmitHighPriorityBundle(UUID uuid, WatchEntry entry, long now) {
        if (!entry.tryAcquireBundleCooldown(now, 60_000L)) return;
        String name = entry.getPlayerName();
        int score = entry.getRiskScore(now, scoreDecayMs, watchlistTtlMs);
        String signals = entry.formatRecentSignals(now, scoreDecayMs, watchlistTtlMs);
        String msptStr = String.format(Locale.US, "%.1fms", getRecentAvgMspt());
        Runnable emit = () -> {
            Player p = Bukkit.getPlayer(uuid);
            int ping = (p != null && p.isOnline()) ? p.getPing() : -1;
            alertManager.alert(name, "Watchlist-HIGH",
                    "Risk=&c" + score + " &7| Ping=&e" + ping + "ms &7| MSPT=&e" + msptStr
                            + " &7| Tin hieu: &f" + signals, false);
        };
        if (Bukkit.isPrimaryThread()) {
            emit.run();
        } else if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, emit);
        }
    }

    public void onPlayerQuit(UUID uuid) {
        lastEliteMobCombat.remove(uuid);
        if (watchlist.size() > 500) {
            long now = System.currentTimeMillis();
            watchlist.entrySet().removeIf(e -> e.getValue().isExpired(now, watchlistTtlMs));
        }
        if (lastDynamicReprobeMs.size() > 500) {
            long now = System.currentTimeMillis();
            lastDynamicReprobeMs.entrySet().removeIf(e -> (now - e.getValue()) > DYNAMIC_REPROBE_COOLDOWN_MS);
        }
    }

    public void shutdown() {
        watchlist.clear();
        lastEliteMobCombat.clear();
        lastDynamicReprobeMs.clear();
    }

    public static String normalizeAxisCategory(String tag) {
        if (tag == null) return "Other";
        if (tag.startsWith("Combat:")) {
            return tag;
        }
        if (tag.startsWith("Vulcan:")) {
            int paren = tag.indexOf('(');
            String base = paren > 0 ? tag.substring(0, paren) : tag;
            return base.toLowerCase(Locale.ROOT);
        }
        int idx = tag.indexOf(':');
        return idx > 0 ? tag.substring(0, idx) : tag;
    }

    public static final class WatchEntry {
        private static final int MAX_SIGNALS = 24;

        private volatile String playerName;
        private volatile long lastUpdatedMs;
        private volatile long lastBundleAlertMs;
        private final List<SignalRecord> signals = new ArrayList<>();

        private long lastMoveNs;
        private int consecutiveTightMoves;
        private volatile long burstFreezeUntilMs;
        private long burstWindowStartMs;
        private int burstFreezesInWindow;

        public WatchEntry(String playerName, long nowMs) {
            this.playerName = playerName;
            this.lastUpdatedMs = nowMs;
        }

        synchronized void touch(String name, long nowMs) {
            this.playerName = name;
            this.lastUpdatedMs = nowMs;
        }

        boolean isExpired(long nowMs, long ttlMs) {
            return (nowMs - lastUpdatedMs) > ttlMs;
        }

        /**
         * Returns true if the player exceeded MAX_BURST_FREEZES_PER_MIN (anti-Blink abuse).
         */
        public synchronized boolean recordMovementPacket(long nowNs, long nowMs) {
            boolean abuseDetected = false;
            if (lastMoveNs > 0L) {
                long delta = nowNs - lastMoveNs;
                if (delta >= 0L && delta < PACKET_BURST_WINDOW_NS) {
                    consecutiveTightMoves++;
                    if (consecutiveTightMoves >= 5) {
                        consecutiveTightMoves = 0;
                        if (burstWindowStartMs == 0L || (nowMs - burstWindowStartMs) > BURST_CAP_WINDOW_MS) {
                            burstWindowStartMs = nowMs;
                            burstFreezesInWindow = 0;
                        }
                        burstFreezesInWindow++;
                        if (burstFreezesInWindow <= MAX_BURST_FREEZES_PER_MIN) {
                            burstFreezeUntilMs = nowMs + PACKET_BURST_FREEZE_MS;
                        } else {
                            // Deny freeze & flag Blink abuse
                            burstFreezeUntilMs = 0L;
                            abuseDetected = true;
                        }
                    }
                } else {
                    consecutiveTightMoves = 0;
                }
            }
            lastMoveNs = nowNs;
            return abuseDetected;
        }

        public boolean isBurstFrozen(long nowMs) {
            return nowMs < burstFreezeUntilMs;
        }

        public synchronized boolean addSignal(String dedupKey, String displayTag, int weight,
                                              long nowMs, long decayMs, long ttlMs, boolean sticky) {
            pruneDecayed(nowMs, decayMs, ttlMs);
            for (int i = 0; i < signals.size(); i++) {
                SignalRecord r = signals.get(i);
                if (r.dedupKey.equals(dedupKey) && (nowMs - r.timestampMs) < 30_000L) {
                    signals.set(i, new SignalRecord(dedupKey, displayTag, Math.max(r.weight, weight), r.timestampMs, r.sticky || sticky));
                    return false;
                }
            }
            if (signals.size() >= MAX_SIGNALS) {
                int removeIdx = 0;
                for (int i = 0; i < signals.size(); i++) {
                    if (!signals.get(i).sticky) {
                        removeIdx = i;
                        break;
                    }
                }
                signals.remove(removeIdx);
            }
            signals.add(new SignalRecord(dedupKey, displayTag, weight, nowMs, sticky));
            this.lastUpdatedMs = nowMs;
            return true;
        }

        public synchronized int getRiskScore(long nowMs, long decayMs, long ttlMs) {
            pruneDecayed(nowMs, decayMs, ttlMs);
            int sum = 0;
            for (SignalRecord r : signals) sum += r.weight;
            return sum;
        }

        public synchronized int getDistinctCategoryCount(long nowMs, long decayMs, long ttlMs) {
            pruneDecayed(nowMs, decayMs, ttlMs);
            Set<String> cats = new HashSet<>();
            for (SignalRecord r : signals) {
                cats.add(normalizeAxisCategory(r.tag));
            }
            return cats.size();
        }

        public synchronized String getPrimaryReason() {
            return signals.isEmpty() ? "Watchlist" : signals.get(0).tag;
        }

        public synchronized String formatRecentSignals(long nowMs, long decayMs, long ttlMs) {
            pruneDecayed(nowMs, decayMs, ttlMs);
            if (signals.isEmpty()) return "(none)";
            StringBuilder sb = new StringBuilder();
            int start = Math.max(0, signals.size() - 5);
            for (int i = start; i < signals.size(); i++) {
                if (!sb.isEmpty()) sb.append(", ");
                sb.append(signals.get(i).tag);
            }
            return sb.toString();
        }

        synchronized boolean tryAcquireBundleCooldown(long nowMs, long cooldownMs) {
            if ((nowMs - lastBundleAlertMs) < cooldownMs) return false;
            lastBundleAlertMs = nowMs;
            return true;
        }

        private void pruneDecayed(long nowMs, long decayMs, long ttlMs) {
            signals.removeIf(r -> (nowMs - r.timestampMs) > (r.sticky ? ttlMs : decayMs));
        }

        public String getPlayerName() {
            return playerName;
        }
    }

    private record SignalRecord(String dedupKey, String tag, int weight, long timestampMs, boolean sticky) {}
}
