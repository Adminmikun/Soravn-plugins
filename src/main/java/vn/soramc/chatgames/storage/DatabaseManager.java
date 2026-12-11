package vn.soramc.chatgames.storage;

import org.bukkit.Bukkit;
import vn.soramc.chatgames.SoraChatGamesPlugin;
import vn.soramc.chatgames.config.RewardConfig;
import vn.soramc.chatgames.model.PendingReward;
import vn.soramc.chatgames.model.PlayerStats;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Quản lý SQLite WAL mode với duy nhất 1 luồng ghi tuần tự (SingleThreadExecutor),
 * đảm bảo không bao giờ xảy ra SQLITE_BUSY hay out-of-order writes.
 * Duy trì cache RAM 3 bảng xếp hạng (Tuần, Tổng, Tốc độ) phục vụ Bảng Trạng Nguyên (GUI + PlaceholderAPI).
 */
public final class DatabaseManager {

    public record LeaderboardEntry(UUID uuid, String name, int weeklyWins, int totalWins, long bestTimeMs) {
    }

    private final SoraChatGamesPlugin plugin;
    private final File dbFile;
    private final Logger logger;
    private final ExecutorService dbExecutor;
    private Connection connection;

    // Cache người chơi online + 3 bảng xếp hạng Top 10 cho Bảng Trạng Nguyên (PlaceholderAPI & GUI)
    private final ConcurrentHashMap<UUID, PlayerStats> onlineCache = new ConcurrentHashMap<>();
    private final AtomicReference<List<LeaderboardEntry>> cachedTopWeekly = new AtomicReference<>(List.of());
    private final AtomicReference<List<LeaderboardEntry>> cachedTopAllTime = new AtomicReference<>(List.of());
    private final AtomicReference<List<LeaderboardEntry>> cachedTopFastest = new AtomicReference<>(List.of());

    // Khóa đồng bộ cho bộ đếm tiền và số lần nổ bậc thưởng theo ngày
    private final Object dailyMoneyLock = new Object();
    private String currentDayKey = "";
    private double dailyMoneySpent = 0.0;
    private long lastMoneyRoundAt = 0L;
    private final ConcurrentHashMap<UUID, Integer> dailyPlayerMoneyWins = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> dailyIpMoneyWins = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> dailyTierRolls = new ConcurrentHashMap<>();

    public DatabaseManager(final SoraChatGamesPlugin plugin, final File dataFolder, final Logger logger) {
        this.plugin = plugin;
        this.dbFile = new File(dataFolder, "sorachatgames.db");
        this.logger = logger;
        this.dbExecutor = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "SoraChatGames-SQLite");
            t.setDaemon(true);
            return t;
        });
    }

    public static String scholarTitleForRank(final int rank) {
        return switch (rank) {
            case 1 -> "Trạng Nguyên";
            case 2 -> "Bảng Nhãn";
            case 3 -> "Thám Hoa";
            default -> (rank >= 4 && rank <= 10) ? "Tiến Sĩ" : "Sĩ Tử";
        };
    }

    public static String scholarColoredTitleForRank(final int rank) {
        return switch (rank) {
            case 1 -> "<gold><bold>Trạng Nguyên</bold></gold>";
            case 2 -> "<aqua><bold>Bảng Nhãn</bold></aqua>";
            case 3 -> "<green><bold>Thám Hoa</bold></green>";
            default -> (rank >= 4 && rank <= 10) ? "<yellow>Tiến Sĩ</yellow>" : "<gray>Sĩ Tử</gray>";
        };
    }

    public void initSync(final ZoneId zoneId) throws SQLException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (final ClassNotFoundException ex) {
            throw new SQLException("Không tìm thấy driver org.sqlite.JDBC trong runtime!", ex);
        }

        if (this.dbFile.getParentFile() != null) {
            this.dbFile.getParentFile().mkdirs();
        }
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + this.dbFile.getAbsolutePath());

        try (final Statement st = this.connection.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL;");
            st.execute("PRAGMA synchronous=NORMAL;");
            st.execute("PRAGMA busy_timeout=5000;");
            st.execute("PRAGMA foreign_keys=ON;");

            st.execute("""
                    CREATE TABLE IF NOT EXISTS player_stats (
                        uuid TEXT PRIMARY KEY,
                        last_name TEXT NOT NULL,
                        total_wins INTEGER NOT NULL DEFAULT 0,
                        weekly_wins INTEGER NOT NULL DEFAULT 0,
                        best_time_ms INTEGER NOT NULL DEFAULT 0,
                        last_win_at INTEGER NOT NULL DEFAULT 0,
                        opt_out INTEGER NOT NULL DEFAULT 0
                    );
                    """);

            st.execute("""
                    CREATE TABLE IF NOT EXISTS pending_rewards (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        uuid TEXT NOT NULL,
                        reward_type TEXT NOT NULL,
                        money_amount REAL NOT NULL DEFAULT 0,
                        item_material TEXT,
                        item_amount INTEGER NOT NULL DEFAULT 0,
                        item_display_name TEXT,
                        item_lore TEXT,
                        item_enchants TEXT,
                        reason TEXT,
                        claimed INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL,
                        claimed_at INTEGER NOT NULL DEFAULT 0
                    );
                    """);
            st.execute("CREATE INDEX IF NOT EXISTS idx_pending_uuid_claimed ON pending_rewards(uuid, claimed);");

            // Di trú an toàn cho DB cũ chưa có cột item_enchants
            try {
                st.execute("ALTER TABLE pending_rewards ADD COLUMN item_enchants TEXT;");
            } catch (final SQLException ignored) {
                // Cột đã tồn tại
            }

            st.execute("""
                    CREATE TABLE IF NOT EXISTS daily_money_claims (
                        day_key TEXT NOT NULL,
                        uuid TEXT NOT NULL,
                        ip TEXT NOT NULL,
                        amount REAL NOT NULL,
                        created_at INTEGER NOT NULL
                    );
                    """);
            st.execute("CREATE INDEX IF NOT EXISTS idx_daily_money_day ON daily_money_claims(day_key);");

            st.execute("""
                    CREATE TABLE IF NOT EXISTS system_meta (
                        meta_key TEXT PRIMARY KEY,
                        meta_value TEXT NOT NULL
                    );
                    """);
        }

        loadDailyMoneyStateSync(zoneId);
        refreshAllLeaderboardsSync();
    }

    private void executeSafe(final Runnable task) {
        if (this.dbExecutor.isShutdown()) {
            return;
        }
        try {
            this.dbExecutor.execute(task);
        } catch (final RejectedExecutionException ignored) {
        }
    }

    private void loadDailyMoneyStateSync(final ZoneId zoneId) throws SQLException {
        final String today = LocalDate.now(zoneId).toString();
        synchronized (this.dailyMoneyLock) {
            this.currentDayKey = today;
            this.dailyMoneySpent = 0.0;
            this.dailyPlayerMoneyWins.clear();
            this.dailyIpMoneyWins.clear();
            this.dailyTierRolls.clear();

            try (final PreparedStatement ps = this.connection.prepareStatement(
                    "SELECT uuid, ip, amount FROM daily_money_claims WHERE day_key = ?")) {
                ps.setString(1, today);
                try (final ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        final UUID uuid = UUID.fromString(rs.getString("uuid"));
                        final String ip = rs.getString("ip");
                        final double amt = rs.getDouble("amount");
                        this.dailyMoneySpent += amt;
                        this.dailyPlayerMoneyWins.merge(uuid, 1, Integer::sum);
                        if (ip != null && !ip.isEmpty()) {
                            this.dailyIpMoneyWins.merge(ip, 1, Integer::sum);
                        }
                    }
                }
            }

            // Nạp bộ đếm số lần nổ các bậc thưởng (ví dụ Jackpot) trong ngày hôm nay
            final String tierPrefix = "tier_roll:" + today + ":";
            try (final PreparedStatement ps = this.connection.prepareStatement(
                    "SELECT meta_key, meta_value FROM system_meta WHERE meta_key LIKE ?")) {
                ps.setString(1, tierPrefix + "%");
                try (final ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        final String key = rs.getString("meta_key");
                        final String tierId = key.substring(tierPrefix.length()).toLowerCase(Locale.ROOT);
                        try {
                            this.dailyTierRolls.put(tierId, Integer.parseInt(rs.getString("meta_value")));
                        } catch (final NumberFormatException ignored) {
                        }
                    }
                }
            }

            final String lastTs = getMetaSync("last_money_round_at");
            if (lastTs != null) {
                try {
                    this.lastMoneyRoundAt = Long.parseLong(lastTs);
                } catch (final NumberFormatException ignored) {
                    this.lastMoneyRoundAt = 0L;
                }
            }
        }
    }

    private String getMetaSync(final String key) throws SQLException {
        try (final PreparedStatement ps = this.connection.prepareStatement(
                "SELECT meta_value FROM system_meta WHERE meta_key = ?")) {
            ps.setString(1, key);
            try (final ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private void setMetaSync(final String key, final String value) throws SQLException {
        try (final PreparedStatement ps = this.connection.prepareStatement(
                "INSERT INTO system_meta(meta_key, meta_value) VALUES(?, ?) " +
                        "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    private void ensureDayRolledLocked(final ZoneId zoneId) {
        final String today = LocalDate.now(zoneId).toString();
        if (!today.equals(this.currentDayKey)) {
            this.currentDayKey = today;
            this.dailyMoneySpent = 0.0;
            this.dailyPlayerMoneyWins.clear();
            this.dailyIpMoneyWins.clear();
            this.dailyTierRolls.clear();
        }
    }

    public double dailyMoneySpent(final ZoneId zoneId) {
        synchronized (this.dailyMoneyLock) {
            ensureDayRolledLocked(zoneId);
            return this.dailyMoneySpent;
        }
    }

    public long lastMoneyRoundAt() {
        synchronized (this.dailyMoneyLock) {
            return this.lastMoneyRoundAt;
        }
    }

    public int playerDailyMoneyWins(final UUID uuid, final ZoneId zoneId) {
        synchronized (this.dailyMoneyLock) {
            ensureDayRolledLocked(zoneId);
            return this.dailyPlayerMoneyWins.getOrDefault(uuid, 0);
        }
    }

    public int ipDailyMoneyWins(final String ip, final ZoneId zoneId) {
        synchronized (this.dailyMoneyLock) {
            ensureDayRolledLocked(zoneId);
            if (ip == null || ip.isEmpty()) return 0;
            return this.dailyIpMoneyWins.getOrDefault(ip, 0);
        }
    }

    public int tierDailyCount(final String tierId, final ZoneId zoneId) {
        synchronized (this.dailyMoneyLock) {
            ensureDayRolledLocked(zoneId);
            return this.dailyTierRolls.getOrDefault(tierId.toLowerCase(Locale.ROOT), 0);
        }
    }

    public void recordTierRoll(final String tierId, final ZoneId zoneId) {
        final String normalized = tierId.toLowerCase(Locale.ROOT);
        final String dayKey;
        final int newCount;
        synchronized (this.dailyMoneyLock) {
            ensureDayRolledLocked(zoneId);
            dayKey = this.currentDayKey;
            newCount = this.dailyTierRolls.merge(normalized, 1, Integer::sum);
        }
        final String metaKey = "tier_roll:" + dayKey + ":" + normalized;
        executeSafe(() -> {
            try {
                setMetaSync(metaKey, String.valueOf(newCount));
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi ghi đếm tier_roll", ex);
            }
        });
    }

    public void recordMoneyWin(final UUID uuid, final String ip, final double amount, final ZoneId zoneId) {
        final String dayKey;
        final long now = System.currentTimeMillis();

        synchronized (this.dailyMoneyLock) {
            ensureDayRolledLocked(zoneId);
            dayKey = this.currentDayKey;
            this.dailyMoneySpent += amount;
            this.lastMoneyRoundAt = now;
            this.dailyPlayerMoneyWins.merge(uuid, 1, Integer::sum);
            if (ip != null && !ip.isEmpty()) {
                this.dailyIpMoneyWins.merge(ip, 1, Integer::sum);
            }
        }

        executeSafe(() -> {
            try (final PreparedStatement ps = this.connection.prepareStatement(
                    "INSERT INTO daily_money_claims(day_key, uuid, ip, amount, created_at) VALUES(?, ?, ?, ?, ?)")) {
                ps.setString(1, dayKey);
                ps.setString(2, uuid.toString());
                ps.setString(3, ip == null ? "" : ip);
                ps.setDouble(4, amount);
                ps.setLong(5, now);
                ps.executeUpdate();
                setMetaSync("last_money_round_at", String.valueOf(now));
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi ghi daily_money_claims", ex);
            }
        });
    }

    // --- Online Player Cache (Chống race Join -> Quit & ghi đè delta) ---

    public PlayerStats peekOnlineStats(final UUID uuid) {
        return this.onlineCache.get(uuid);
    }

    public PlayerStats getOnlineStats(final UUID uuid, final String fallbackName) {
        return this.onlineCache.computeIfAbsent(uuid, id -> PlayerStats.empty(id, fallbackName));
    }

    public boolean isOptedOut(final UUID uuid) {
        final PlayerStats stats = this.onlineCache.get(uuid);
        return stats != null && stats.isOptOut();
    }

    public void loadPlayerAsync(final UUID uuid, final String playerName) {
        executeSafe(() -> {
            try (final PreparedStatement ps = this.connection.prepareStatement(
                    "SELECT last_name, total_wins, weekly_wins, best_time_ms, last_win_at, opt_out FROM player_stats WHERE uuid = ?")) {
                ps.setString(1, uuid.toString());
                PlayerStats loaded = null;
                try (final ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        loaded = PlayerStats.fromDb(
                                uuid,
                                playerName,
                                rs.getInt("total_wins"),
                                rs.getInt("weekly_wins"),
                                rs.getLong("best_time_ms"),
                                rs.getLong("last_win_at"),
                                rs.getInt("opt_out") == 1
                        );
                    }
                }
                final PlayerStats finalLoaded = loaded;
                this.plugin.runSyncSafely(() -> {
                    if (Bukkit.getPlayer(uuid) == null) {
                        return;
                    }
                    if (finalLoaded != null) {
                        this.onlineCache.compute(uuid, (id, existing) -> {
                            if (existing == null) {
                                return finalLoaded;
                            }
                            existing.setLastName(playerName);
                            existing.mergeFromDb(finalLoaded);
                            return existing;
                        });
                    } else {
                        this.onlineCache.computeIfAbsent(uuid, id -> PlayerStats.empty(id, playerName));
                    }
                });
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi nạp player_stats cho " + playerName, ex);
            }
        });
    }

    public void evictPlayer(final UUID uuid) {
        this.onlineCache.remove(uuid);
    }

    public void recordWinAsync(final UUID uuid, final String playerName, final long elapsedMs) {
        final long now = System.currentTimeMillis();
        final PlayerStats stats = Bukkit.getPlayer(uuid) != null
                ? getOnlineStats(uuid, playerName)
                : this.onlineCache.get(uuid);
        if (stats != null) {
            stats.setLastName(playerName);
            stats.recordWin(elapsedMs, now);
        }

        executeSafe(() -> {
            try (final PreparedStatement ps = this.connection.prepareStatement("""
                    INSERT INTO player_stats(uuid, last_name, total_wins, weekly_wins, best_time_ms, last_win_at, opt_out)
                    VALUES(?, ?, 1, 1, ?, ?, 0)
                    ON CONFLICT(uuid) DO UPDATE SET
                        last_name = excluded.last_name,
                        total_wins = player_stats.total_wins + 1,
                        weekly_wins = player_stats.weekly_wins + 1,
                        last_win_at = excluded.last_win_at,
                        best_time_ms = CASE
                            WHEN player_stats.best_time_ms <= 0 THEN excluded.best_time_ms
                            WHEN excluded.best_time_ms > 0 AND excluded.best_time_ms < player_stats.best_time_ms THEN excluded.best_time_ms
                            ELSE player_stats.best_time_ms
                        END
                    """)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, playerName);
                ps.setLong(3, elapsedMs);
                ps.setLong(4, now);
                ps.executeUpdate();
                // Cập nhật luôn cache Bảng Trạng Nguyên ngay sau khi ghi thắng
                refreshAllLeaderboardsSync();
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi cập nhật chiến thắng cho " + playerName, ex);
            }
        });
    }

    public boolean toggleOptOut(final UUID uuid, final String playerName) {
        final PlayerStats stats = getOnlineStats(uuid, playerName);
        final boolean newValue = !stats.isOptOut();
        stats.setOptOut(newValue);

        executeSafe(() -> {
            try (final PreparedStatement ps = this.connection.prepareStatement("""
                    INSERT INTO player_stats(uuid, last_name, opt_out) VALUES(?, ?, ?)
                    ON CONFLICT(uuid) DO UPDATE SET last_name = excluded.last_name, opt_out = excluded.opt_out
                    """)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, playerName);
                ps.setInt(3, newValue ? 1 : 0);
                ps.executeUpdate();
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi lưu opt_out cho " + playerName, ex);
            }
        });
        return newValue;
    }

    // --- Pending Rewards & Atomic Claim chống Dupe (bảo toàn cả phù phép vật phẩm) ---

    public CompletableFuture<Void> addPendingMoneyAsync(final UUID uuid, final double amount, final String reason) {
        if (this.dbExecutor.isShutdown()) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.runAsync(() -> {
            try {
                insertPendingSync(uuid, "MONEY", amount, null, 0, null, null, null, reason);
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi lưu pending money reward", ex);
            }
        }, this.dbExecutor);
    }

    public CompletableFuture<Void> addPendingItemAsync(
            final UUID uuid,
            final RewardConfig.ItemRewardSpec spec,
            final String reason
    ) {
        if (this.dbExecutor.isShutdown()) {
            return CompletableFuture.completedFuture(null);
        }
        final String joinedLore = spec.lore().isEmpty() ? "" : String.join("\n", spec.lore());
        final String enchantsStr = spec.serializeEnchantments();
        return CompletableFuture.runAsync(() -> {
            try {
                insertPendingSync(
                        uuid, "ITEM", 0.0, spec.material().name(), spec.amount(),
                        spec.displayName(), joinedLore, enchantsStr, reason
                );
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi lưu pending item reward", ex);
            }
        }, this.dbExecutor);
    }

    public CompletableFuture<Void> addPendingItemPartialAsync(
            final UUID uuid,
            final PendingReward original,
            final int leftoverAmount
    ) {
        if (leftoverAmount <= 0 || this.dbExecutor.isShutdown()) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.runAsync(() -> {
            try {
                insertPendingSync(
                        uuid,
                        "ITEM",
                        0.0,
                        original.itemMaterial(),
                        leftoverAmount,
                        original.itemDisplayName(),
                        original.itemLoreJoined(),
                        original.itemEnchants(),
                        original.reason()
                );
            } catch (final SQLException ex) {
                this.logger.log(Level.SEVERE, "Lỗi lưu partial leftover pending item!", ex);
            }
        }, this.dbExecutor);
    }

    private void insertPendingSync(
            final UUID uuid,
            final String type,
            final double money,
            final String material,
            final int amount,
            final String displayName,
            final String lore,
            final String enchants,
            final String reason
    ) throws SQLException {
        try (final PreparedStatement ps = this.connection.prepareStatement("""
                INSERT INTO pending_rewards(
                    uuid, reward_type, money_amount, item_material, item_amount,
                    item_display_name, item_lore, item_enchants, reason, claimed, created_at
                ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
                """)) {
            ps.setString(1, uuid.toString());
            ps.setString(2, type);
            ps.setDouble(3, money);
            ps.setString(4, material);
            ps.setInt(5, amount);
            ps.setString(6, displayName);
            ps.setString(7, lore);
            ps.setString(8, enchants);
            ps.setString(9, reason);
            ps.setLong(10, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    public CompletableFuture<Integer> countPendingRewardsAsync(final UUID uuid) {
        if (this.dbExecutor.isShutdown()) {
            return CompletableFuture.completedFuture(0);
        }
        return CompletableFuture.supplyAsync(() -> {
            try (final PreparedStatement ps = this.connection.prepareStatement(
                    "SELECT COUNT(*) FROM pending_rewards WHERE uuid = ? AND claimed = 0")) {
                ps.setString(1, uuid.toString());
                try (final ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi đếm pending_rewards", ex);
                return 0;
            }
        }, this.dbExecutor);
    }

    public CompletableFuture<List<PendingReward>> claimPendingAtomicAsync(final UUID uuid, final int freeInventorySlots) {
        if (this.dbExecutor.isShutdown()) {
            return CompletableFuture.completedFuture(List.of());
        }
        return CompletableFuture.supplyAsync(() -> {
            final List<PendingReward> claimedList = new ArrayList<>();
            try {
                this.connection.setAutoCommit(false);
                final List<PendingReward> candidates = new ArrayList<>();
                try (final PreparedStatement ps = this.connection.prepareStatement("""
                        SELECT id, reward_type, money_amount, item_material, item_amount,
                               item_display_name, item_lore, item_enchants, reason
                        FROM pending_rewards
                        WHERE uuid = ? AND claimed = 0
                        ORDER BY id ASC
                        """)) {
                    ps.setString(1, uuid.toString());
                    try (final ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            candidates.add(new PendingReward(
                                    rs.getLong("id"),
                                    uuid,
                                    rs.getString("reward_type"),
                                    rs.getDouble("money_amount"),
                                    rs.getString("item_material"),
                                    rs.getInt("item_amount"),
                                    rs.getString("item_display_name"),
                                    rs.getString("item_lore"),
                                    rs.getString("item_enchants"),
                                    rs.getString("reason")
                            ));
                        }
                    }
                }

                int remainingSlots = Math.max(0, freeInventorySlots);
                final long now = System.currentTimeMillis();
                try (final PreparedStatement upd = this.connection.prepareStatement(
                        "UPDATE pending_rewards SET claimed = 1, claimed_at = ? WHERE id = ? AND uuid = ? AND claimed = 0")) {
                    for (final PendingReward r : candidates) {
                        if ("ITEM".equalsIgnoreCase(r.rewardType())) {
                            if (remainingSlots <= 0) {
                                continue;
                            }
                            remainingSlots--;
                        }
                        upd.setLong(1, now);
                        upd.setLong(2, r.id());
                        upd.setString(3, uuid.toString());
                        if (upd.executeUpdate() == 1) {
                            claimedList.add(r);
                        }
                    }
                }
                this.connection.commit();
            } catch (final SQLException ex) {
                try {
                    this.connection.rollback();
                } catch (final SQLException ignored) {
                }
                this.logger.log(Level.WARNING, "Lỗi atomic claimPending", ex);
                claimedList.clear();
            } finally {
                try {
                    this.connection.setAutoCommit(true);
                } catch (final SQLException ignored) {
                }
            }
            return claimedList;
        }, this.dbExecutor);
    }

    public CompletableFuture<Void> rollbackPendingClaimAsync(final Collection<Long> rewardIds) {
        if (rewardIds == null || rewardIds.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        final List<Long> copy = List.copyOf(rewardIds);
        if (this.dbExecutor.isShutdown()) {
            rollbackPendingClaimSync(copy);
            return CompletableFuture.completedFuture(null);
        }
        try {
            return CompletableFuture.runAsync(() -> rollbackPendingClaimDirect(copy), this.dbExecutor);
        } catch (final RejectedExecutionException ex) {
            rollbackPendingClaimSync(copy);
            return CompletableFuture.completedFuture(null);
        }
    }

    public void rollbackPendingClaimSync(final Collection<Long> rewardIds) {
        if (rewardIds == null || rewardIds.isEmpty()) {
            return;
        }
        final List<Long> copy = List.copyOf(rewardIds);
        if (!this.dbExecutor.isShutdown() && !Thread.currentThread().getName().equals("SoraChatGames-SQLite")) {
            try {
                this.dbExecutor.submit(() -> rollbackPendingClaimDirect(copy)).get(5, TimeUnit.SECONDS);
                return;
            } catch (final Exception ignored) {
            }
        }
        rollbackPendingClaimDirect(copy);
    }

    private synchronized void rollbackPendingClaimDirect(final List<Long> rewardIds) {
        if (this.connection == null) {
            return;
        }
        try {
            if (this.connection.isClosed()) {
                return;
            }
            try (final PreparedStatement ps = this.connection.prepareStatement(
                    "UPDATE pending_rewards SET claimed = 0, claimed_at = 0 WHERE id = ?")) {
                for (final long id : rewardIds) {
                    ps.setLong(1, id);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        } catch (final SQLException ex) {
            this.logger.log(Level.SEVERE, "Lỗi rollback pending_rewards!", ex);
        }
    }

    // --- Bảng Trạng Nguyên Caches (Tuần / Tổng / Tốc độ) & Idempotent Weekly Reset ---

    public List<LeaderboardEntry> cachedTopWeekly() {
        return this.cachedTopWeekly.get();
    }

    public List<LeaderboardEntry> cachedTopAllTime() {
        return this.cachedTopAllTime.get();
    }

    public List<LeaderboardEntry> cachedTopFastest() {
        return this.cachedTopFastest.get();
    }

    public int findRankInCached(final List<LeaderboardEntry> board, final UUID uuid) {
        if (uuid == null || board == null) return 0;
        for (int i = 0; i < board.size(); i++) {
            if (uuid.equals(board.get(i).uuid())) {
                return i + 1;
            }
        }
        return 0;
    }

    public void refreshTopWeeklyAsync() {
        executeSafe(() -> {
            try {
                refreshAllLeaderboardsSync();
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi làm mới cache Bảng Trạng Nguyên", ex);
            }
        });
    }

    private void refreshAllLeaderboardsSync() throws SQLException {
        this.cachedTopWeekly.set(queryLeaderboardSync("""
                SELECT uuid, last_name, weekly_wins, total_wins, best_time_ms
                FROM player_stats
                WHERE weekly_wins > 0
                ORDER BY weekly_wins DESC, last_win_at ASC
                LIMIT 10
                """));
        this.cachedTopAllTime.set(queryLeaderboardSync("""
                SELECT uuid, last_name, weekly_wins, total_wins, best_time_ms
                FROM player_stats
                WHERE total_wins > 0
                ORDER BY total_wins DESC, last_win_at ASC
                LIMIT 10
                """));
        this.cachedTopFastest.set(queryLeaderboardSync("""
                SELECT uuid, last_name, weekly_wins, total_wins, best_time_ms
                FROM player_stats
                WHERE best_time_ms > 0
                ORDER BY best_time_ms ASC, last_win_at ASC
                LIMIT 10
                """));
    }

    private List<LeaderboardEntry> queryLeaderboardSync(final String sql) throws SQLException {
        final List<LeaderboardEntry> list = new ArrayList<>(10);
        try (final PreparedStatement ps = this.connection.prepareStatement(sql);
             final ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new LeaderboardEntry(
                        UUID.fromString(rs.getString("uuid")),
                        rs.getString("last_name"),
                        rs.getInt("weekly_wins"),
                        rs.getInt("total_wins"),
                        rs.getLong("best_time_ms")
                ));
            }
        }
        return List.copyOf(list);
    }

    public CompletableFuture<Boolean> checkAndRunWeeklyResetAsync(
            final ZoneId zoneId,
            final Map<Integer, RewardConfig.WeeklyRankReward> weeklyRewards
    ) {
        if (this.dbExecutor.isShutdown()) {
            return CompletableFuture.completedFuture(false);
        }
        final ZonedDateTime now = ZonedDateTime.now(zoneId);
        final int isoYear = now.get(WeekFields.ISO.weekBasedYear());
        final int isoWeek = now.get(WeekFields.ISO.weekOfWeekBasedYear());
        final String currentWeekKey = String.format("%04d-W%02d", isoYear, isoWeek);

        return CompletableFuture.supplyAsync(() -> {
            try {
                final String lastWeek = getMetaSync("last_weekly_reset");
                if (lastWeek == null) {
                    setMetaSync("last_weekly_reset", currentWeekKey);
                    return false;
                }
                if (currentWeekKey.compareTo(lastWeek) <= 0) {
                    return false;
                }

                this.connection.setAutoCommit(false);
                final List<LeaderboardEntry> top3 = new ArrayList<>(3);
                try (final PreparedStatement ps = this.connection.prepareStatement("""
                        SELECT uuid, last_name, weekly_wins, total_wins, best_time_ms
                        FROM player_stats
                        WHERE weekly_wins > 0
                        ORDER BY weekly_wins DESC, last_win_at ASC
                        LIMIT 3
                        """)) {
                    try (final ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            top3.add(new LeaderboardEntry(
                                    UUID.fromString(rs.getString("uuid")),
                                    rs.getString("last_name"),
                                    rs.getInt("weekly_wins"),
                                    rs.getInt("total_wins"),
                                    rs.getLong("best_time_ms")
                            ));
                        }
                    }
                }

                for (int i = 0; i < top3.size(); i++) {
                    final int rank = i + 1;
                    final RewardConfig.WeeklyRankReward reward = weeklyRewards.get(rank);
                    if (reward == null) continue;
                    final UUID winnerUuid = top3.get(i).uuid();
                    final String reason = scholarTitleForRank(rank) + " tuần " + lastWeek;
                    if (reward.money() > 0.0) {
                        insertPendingSync(winnerUuid, "MONEY", reward.money(), null, 0, null, null, null, reason);
                    }
                    if (reward.item() != null) {
                        final RewardConfig.ItemRewardSpec item = reward.item();
                        final String lore = item.lore().isEmpty() ? "" : String.join("\n", item.lore());
                        insertPendingSync(
                                winnerUuid, "ITEM", 0.0, item.material().name(), item.amount(),
                                item.displayName(), lore, item.serializeEnchantments(), reason
                        );
                    }
                }

                try (final Statement st = this.connection.createStatement()) {
                    st.executeUpdate("UPDATE player_stats SET weekly_wins = 0;");
                }
                setMetaSync("last_weekly_reset", currentWeekKey);
                this.connection.commit();

                refreshAllLeaderboardsSync();
                this.plugin.runSyncSafely(() -> {
                    for (final PlayerStats cached : this.onlineCache.values()) {
                        cached.resetWeekly();
                    }
                });
                this.logger.info("Đã chốt Bảng Trạng Nguyên tuần " + lastWeek + " -> " + currentWeekKey
                        + " (trao thưởng Top " + top3.size() + ").");
                return !top3.isEmpty();
            } catch (final SQLException ex) {
                try {
                    this.connection.rollback();
                } catch (final SQLException ignored) {
                }
                this.logger.log(Level.SEVERE, "Lỗi chốt BXH tuần!", ex);
                return false;
            } finally {
                try {
                    this.connection.setAutoCommit(true);
                } catch (final SQLException ignored) {
                }
            }
        }, this.dbExecutor);
    }

    public void shutdown() {
        this.dbExecutor.shutdown();
        boolean terminated = false;
        try {
            terminated = this.dbExecutor.awaitTermination(8, TimeUnit.SECONDS);
            if (!terminated) {
                this.dbExecutor.shutdownNow();
            }
        } catch (final InterruptedException ex) {
            this.dbExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }

        if (this.connection != null) {
            if (terminated) {
                try (final Statement st = this.connection.createStatement()) {
                    st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
                } catch (final SQLException ignored) {
                }
            }
            try {
                this.connection.close();
            } catch (final SQLException ex) {
                this.logger.log(Level.WARNING, "Lỗi đóng kết nối SQLite", ex);
            }
        }
    }
}
