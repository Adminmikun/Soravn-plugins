package vn.soramc.soracheck.util;

import io.papermc.paper.ban.BanListType;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import vn.soramc.soracheck.SoraCheckPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Persistent 3-Strike Warning/Kick -> 4th-Strike 3-Day Ban Manager (V5):
 * - Strikes 1..3: Kick with explicit reminder of which mod/client to remove.
 * - Strike 4: Ban for banDurationHours (72h = 3 days) using Paper Player#ban / BanListType.PROFILE
 *   with Date fallback (compatible across Paper 1.20.4 -> Leaf 26.3 offline-mode + Floodgate)
 *   AND resets count to 0 while preserving totalBans history across expireMs.
 * - Reconnect during dedupCooldownMs: does NOT increment strike, but STILL KICKS the player (zero bypass).
 * - Atomic file write (strikes.yml.tmp -> strikes.yml) + clean shutdown awaitTermination.
 */
public final class StrikeManager {

    private final SoraCheckPlugin plugin;
    private final AlertManager alertManager;
    private final File storageFile;
    private final Map<UUID, StrikeRecord> records = new ConcurrentHashMap<>();
    private final ExecutorService saveExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SoraCheck-StrikeIO");
        t.setDaemon(true);
        return t;
    });

    private volatile int maxKicksBeforeBan = 3;
    private volatile long banDurationHours = 72L;
    private volatile long dedupCooldownMs = 20000L;
    private volatile long expireMs = 30L * 24L * 3600L * 1000L;
    private volatile String customBanCommand = "";
    private volatile String kickMessageTemplate = "";
    private volatile String banMessageTemplate = "";

    public StrikeManager(SoraCheckPlugin plugin, AlertManager alertManager) {
        this.plugin = plugin;
        this.alertManager = alertManager;
        this.storageFile = new File(plugin.getDataFolder(), "strikes.yml");
        reload();
        loadFromDisk();
    }

    public void reload() {
        var cfg = plugin.getConfig();
        this.maxKicksBeforeBan = Math.max(1, cfg.getInt("strikes.max-kicks-before-ban", 3));
        this.banDurationHours = Math.max(1L, cfg.getLong("strikes.ban-duration-hours", 72L));
        this.dedupCooldownMs = Math.max(3L, cfg.getLong("strikes.dedup-cooldown-seconds", 20L)) * 1000L;
        long expireDays = cfg.getLong("strikes.expire-days", 30L);
        this.expireMs = expireDays > 0 ? expireDays * 24L * 3600L * 1000L : 0L;
        this.customBanCommand = cfg.getString("strikes.custom-ban-command", "").trim();
        this.kickMessageTemplate = cfg.getString("strikes.kick-message",
                "&c&l[SoraMC] CANH CAO VI PHAM LAN %strike%/%max_kicks%\n"
                        + "&7Phat hien mod/client cam: &e%reason%\n"
                        + "&fVui long go bo: &c%mod% &ftruoc khi vao lai server!\n"
                        + "&7(Vi pham lan %ban_at% se bi BAN %ban_days% NGAY)");
        this.banMessageTemplate = cfg.getString("strikes.ban-message",
                "&4&l[SoraMC] TAI KHOAN BI CAM %ban_days% NGAY (VI PHAM LAN %strike%)\n"
                        + "&7Ly do: &e%reason%\n&7Mod/Client vi pham: &c%mod%");
    }

    private void loadFromDisk() {
        if (!storageFile.exists()) return;
        try {
            YamlConfiguration yml = YamlConfiguration.loadConfiguration(storageFile);
            ConfigurationSection root = yml.getConfigurationSection("players");
            if (root == null) return;
            long now = System.currentTimeMillis();
            for (String key : root.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(key);
                    int count = root.getInt(key + ".count", 0);
                    int totalBans = root.getInt(key + ".total-bans", 0);
                    long lastTs = root.getLong(key + ".last-strike-ms", 0L);
                    String lastMod = root.getString(key + ".last-mod", "Unknown");
                    String lastName = root.getString(key + ".last-name", "Unknown");
                    boolean expired = expireMs > 0L && lastTs > 0L && (now - lastTs) > expireMs;
                    int effectiveCount = expired ? 0 : count;
                    if (effectiveCount > 0 || totalBans > 0) {
                        records.put(uuid, new StrikeRecord(effectiveCount, totalBans, lastTs, 0L, lastMod, lastName));
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("Could not load strikes.yml: " + t.getMessage());
        }
    }

    private Map<UUID, StrikeRecord> createSnapshot() {
        Map<UUID, StrikeRecord> snapshot = new ConcurrentHashMap<>();
        for (var e : records.entrySet()) {
            StrikeRecord r = e.getValue();
            synchronized (r) {
                snapshot.put(e.getKey(), new StrikeRecord(r.count, r.totalBans, r.lastStrikeMs, r.lastBanMs, r.lastMod, r.lastName));
            }
        }
        return snapshot;
    }

    private void saveAsync() {
        if (saveExecutor.isShutdown()) return;
        Map<UUID, StrikeRecord> snapshot = createSnapshot();
        saveExecutor.execute(() -> writeSnapshotAtomic(snapshot));
    }

    private void writeSnapshotAtomic(Map<UUID, StrikeRecord> snapshot) {
        try {
            if (!plugin.getDataFolder().exists()) {
                plugin.getDataFolder().mkdirs();
            }
            YamlConfiguration yml = new YamlConfiguration();
            for (var e : snapshot.entrySet()) {
                String base = "players." + e.getKey().toString();
                StrikeRecord r = e.getValue();
                yml.set(base + ".count", r.count);
                yml.set(base + ".total-bans", r.totalBans);
                yml.set(base + ".last-strike-ms", r.lastStrikeMs);
                yml.set(base + ".last-mod", r.lastMod);
                yml.set(base + ".last-name", r.lastName);
            }
            File tmp = new File(plugin.getDataFolder(), "strikes.yml.tmp");
            yml.save(tmp);
            try {
                Files.move(tmp.toPath(), storageFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp.toPath(), storageFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            plugin.getLogger().warning("Failed to save strikes.yml: " + ex.getMessage());
        }
    }

    /**
     * Thread-safe entrypoint: can be called from Netty, Async, or Main Thread.
     */
    public void recordStrike(Player player, String module, String modToRemove, String detailReason) {
        recordStrike(player, module, modToRemove, detailReason, false);
    }

    public void recordStrike(Player player, String module, String modToRemove, String detailReason, boolean forceBypass) {
        if (player == null) return;
        recordStrike(player.getUniqueId(), player.getName(), module, modToRemove, detailReason, forceBypass);
    }

    public void recordStrike(UUID uuid, String playerName, String module, String modToRemove, String detailReason) {
        recordStrike(uuid, playerName, module, modToRemove, detailReason, false);
    }

    public void recordStrike(UUID uuid, String playerName, String module, String modToRemove, String detailReason, boolean forceBypass) {
        if (uuid == null || (!forceBypass && plugin.hasBypassCached(uuid))) return;
        String safeMod = sanitizeArg(modToRemove, 64);
        String safeReason = sanitizeArg(detailReason, 120);

        Runnable task = () -> executeStrikeOnMainThread(uuid, playerName, module, safeMod, safeReason, forceBypass);
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    private void executeStrikeOnMainThread(UUID uuid, String playerName, String module, String modToRemove, String detailReason, boolean forceBypass) {
        Player onlinePlayer = Bukkit.getPlayer(uuid);
        if (!forceBypass) {
            if (onlinePlayer != null && onlinePlayer.hasPermission("soracheck.bypass")) return;
            if (plugin.hasBypassCached(uuid)) return;
        }

        String effectiveName = onlinePlayer != null ? onlinePlayer.getName() : playerName;
        long now = System.currentTimeMillis();
        StrikeRecord rec = records.computeIfAbsent(uuid, k -> new StrikeRecord(0, 0, 0L, 0L, "", effectiveName));

        int banAt = maxKicksBeforeBan + 1;
        int strikeToApply;
        boolean deduplicated;
        synchronized (rec) {
            if (rec.lastBanMs > 0L && (now - rec.lastBanMs) < dedupCooldownMs) {
                if (onlinePlayer != null && onlinePlayer.isOnline()) {
                    String banMsg = formatMessage(banMessageTemplate, effectiveName, banAt, banAt, modToRemove, detailReason);
                    onlinePlayer.kickPlayer(banMsg);
                }
                return;
            }
            if (expireMs > 0L && rec.lastStrikeMs > 0L && (now - rec.lastStrikeMs) > expireMs) {
                rec.count = 0;
            }
            if (rec.lastStrikeMs > 0L && (now - rec.lastStrikeMs) < dedupCooldownMs && rec.count > 0) {
                // Within dedup window: do NOT increment count, but STILL KICK so fast-reconnect cannot bypass!
                deduplicated = true;
                strikeToApply = rec.count;
            } else {
                deduplicated = false;
                rec.count++;
                rec.lastStrikeMs = now;
                rec.lastMod = modToRemove;
                rec.lastName = effectiveName;
                strikeToApply = rec.count;
            }
        }

        if (strikeToApply <= maxKicksBeforeBan) {
            if (!deduplicated) {
                saveAsync();
                alertManager.alert(effectiveName, module,
                        "Strike &e" + strikeToApply + "/" + maxKicksBeforeBan + " &7(KICK) -> &c"
                                + modToRemove + " &8(" + detailReason + ")", false);
            }
            if (onlinePlayer != null && onlinePlayer.isOnline()) {
                String kickMsg = formatMessage(kickMessageTemplate, effectiveName, strikeToApply, banAt, modToRemove, detailReason);
                onlinePlayer.kickPlayer(kickMsg);
            }
        } else {
            synchronized (rec) {
                rec.count = 0;
                rec.totalBans++;
                rec.lastStrikeMs = now;
                rec.lastBanMs = now;
                rec.lastMod = modToRemove;
                rec.lastName = effectiveName;
            }
            saveAsync();

            alertManager.alert(effectiveName, module,
                    "Strike &4" + strikeToApply + " &c(BAN " + banDurationHours + "h) -> &c"
                            + modToRemove + " &8(" + detailReason + ")", false);

            String banMsg = formatMessage(banMessageTemplate, effectiveName, strikeToApply, banAt, modToRemove, detailReason);
            String plainReason = ChatColor.stripColor(banMsg).replace("\n", " | ");

            if (!customBanCommand.isEmpty()) {
                String cmd = customBanCommand
                        .replace("%strike%", String.valueOf(strikeToApply))
                        .replace("%ban_hours%", String.valueOf(banDurationHours))
                        .replace("%ban_days%", formatBanDays())
                        .replace("%player%", sanitizeCommandPlayer(effectiveName))
                        .replace("%mod%", sanitizeCommandArg(modToRemove, 48))
                        .replace("%reason%", sanitizeCommandArg(detailReason, 96));
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
                if (onlinePlayer != null && onlinePlayer.isOnline()) {
                    onlinePlayer.kickPlayer(banMsg);
                }
            } else {
                applyProfileBan(onlinePlayer, uuid, effectiveName, plainReason, banMsg);
            }
        }
    }

    private void applyProfileBan(Player onlinePlayer, UUID uuid, String effectiveName, String plainReason, String banMsg) {
        Duration dur = Duration.ofHours(banDurationHours);
        Date expiresDate = Date.from(Instant.now().plus(dur));
        try {
            if (onlinePlayer != null && onlinePlayer.isOnline()) {
                onlinePlayer.ban(plainReason, dur, "SoraCheck", false);
                onlinePlayer.kickPlayer(banMsg);
                return;
            }
            Bukkit.getBanList(BanListType.PROFILE).addBan(
                    Bukkit.createProfile(uuid, effectiveName), plainReason, dur, "SoraCheck");
        } catch (Throwable fallbackErr) {
            try {
                var profile = (onlinePlayer != null)
                        ? onlinePlayer.getPlayerProfile()
                        : Bukkit.createProfile(uuid, effectiveName);
                Bukkit.getBanList(BanListType.PROFILE).addBan(profile, plainReason, expiresDate, "SoraCheck");
                if (onlinePlayer != null && onlinePlayer.isOnline()) {
                    onlinePlayer.kickPlayer(banMsg);
                }
            } catch (Throwable ex) {
                plugin.getLogger().severe("Failed to apply profile ban for " + effectiveName + ": " + ex.getMessage());
                if (onlinePlayer != null && onlinePlayer.isOnline()) {
                    onlinePlayer.kickPlayer(banMsg);
                }
            }
        }
    }

    private String formatMessage(String template, String playerName, int strike, int banAt, String mod, String reason) {
        String raw = template
                .replace("%strike%", String.valueOf(strike))
                .replace("%max_kicks%", String.valueOf(maxKicksBeforeBan))
                .replace("%ban_at%", String.valueOf(banAt))
                .replace("%ban_hours%", String.valueOf(banDurationHours))
                .replace("%ban_days%", formatBanDays())
                .replace("%player%", playerName)
                .replace("%mod%", mod)
                .replace("%reason%", reason);
        return alertManager.color(raw);
    }

    private String formatBanDays() {
        if (banDurationHours % 24L == 0L) {
            return String.valueOf(banDurationHours / 24L);
        }
        return String.format(Locale.ROOT, "%.1f", banDurationHours / 24.0);
    }

    private String sanitizeArg(String s, int maxLen) {
        if (s == null) return "Unknown";
        String clean = s.replaceAll("[\\r\\n\\t]", " ").trim();
        if (clean.length() > maxLen) clean = clean.substring(0, maxLen);
        return clean.isEmpty() ? "Unknown" : clean;
    }

    private String sanitizeCommandPlayer(String s) {
        if (s == null) return "Unknown";
        String clean = s.replaceAll("[^A-Za-z0-9_.*]", "");
        if (clean.length() > 32) clean = clean.substring(0, 32);
        return clean.isEmpty() ? "Unknown" : clean;
    }

    private String sanitizeCommandArg(String s, int maxLen) {
        if (s == null) return "Unknown";
        String clean = s.replaceAll("[^A-Za-z0-9 _.:/(),]", " ")
                .replaceAll("\\s+", " ").trim();
        if (clean.length() > maxLen) clean = clean.substring(0, maxLen).trim();
        return clean.isEmpty() ? "Unknown" : clean;
    }

    public int getMaxKicksBeforeBan() { return maxKicksBeforeBan; }
    public long getBanDurationHours() { return banDurationHours; }

    public int getStrikeCount(UUID uuid) {
        StrikeRecord rec = records.get(uuid);
        if (rec == null) return 0;
        synchronized (rec) {
            if (expireMs > 0L && rec.lastStrikeMs > 0L && (System.currentTimeMillis() - rec.lastStrikeMs) > expireMs) {
                return 0;
            }
            return rec.count;
        }
    }

    public int getTotalBans(UUID uuid) {
        StrikeRecord rec = records.get(uuid);
        if (rec == null) return 0;
        synchronized (rec) {
            return rec.totalBans;
        }
    }

    public String getLastMod(UUID uuid) {
        StrikeRecord rec = records.get(uuid);
        if (rec == null) return "(khong co)";
        synchronized (rec) {
            return rec.lastMod == null || rec.lastMod.isEmpty() ? "(khong co)" : rec.lastMod;
        }
    }

    public UUID findUuidByName(String name) {
        if (name == null) return null;
        for (var e : records.entrySet()) {
            StrikeRecord r = e.getValue();
            synchronized (r) {
                if (name.equalsIgnoreCase(r.lastName)) {
                    return e.getKey();
                }
            }
        }
        return null;
    }

    public boolean resetStrikes(UUID uuid) {
        StrikeRecord removed = records.remove(uuid);
        if (removed != null) {
            saveAsync();
            return true;
        }
        return false;
    }

    public void shutdown() {
        saveExecutor.shutdown();
        try {
            if (!saveExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                saveExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            saveExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        writeSnapshotAtomic(createSnapshot());
    }

    private static final class StrikeRecord {
        int count;
        int totalBans;
        long lastStrikeMs;
        long lastBanMs;
        String lastMod;
        String lastName;

        StrikeRecord(int count, int totalBans, long lastStrikeMs, long lastBanMs, String lastMod, String lastName) {
            this.count = count;
            this.totalBans = totalBans;
            this.lastStrikeMs = lastStrikeMs;
            this.lastBanMs = lastBanMs;
            this.lastMod = lastMod;
            this.lastName = lastName;
        }
    }
}
