package vn.soramc.chatgames.model;

import java.util.UUID;

public final class PlayerStats {

    private final UUID uuid;
    private String lastName;
    private int totalWins;
    private int weeklyWins;
    private long bestTimeMs;
    private long lastWinAt;
    private boolean optOut;

    private boolean loadedFromDb;
    private boolean optOutDirty;

    public PlayerStats(
            final UUID uuid,
            final String lastName,
            final int totalWins,
            final int weeklyWins,
            final long bestTimeMs,
            final long lastWinAt,
            final boolean optOut
    ) {
        this(uuid, lastName, totalWins, weeklyWins, bestTimeMs, lastWinAt, optOut, false);
    }

    private PlayerStats(
            final UUID uuid,
            final String lastName,
            final int totalWins,
            final int weeklyWins,
            final long bestTimeMs,
            final long lastWinAt,
            final boolean optOut,
            final boolean loadedFromDb
    ) {
        this.uuid = uuid;
        this.lastName = lastName;
        this.totalWins = totalWins;
        this.weeklyWins = weeklyWins;
        this.bestTimeMs = bestTimeMs;
        this.lastWinAt = lastWinAt;
        this.optOut = optOut;
        this.loadedFromDb = loadedFromDb;
        this.optOutDirty = false;
    }

    public static PlayerStats empty(final UUID uuid, final String name) {
        return new PlayerStats(uuid, name, 0, 0, 0L, 0L, false, false);
    }

    public static PlayerStats fromDb(
            final UUID uuid,
            final String lastName,
            final int totalWins,
            final int weeklyWins,
            final long bestTimeMs,
            final long lastWinAt,
            final boolean optOut
    ) {
        return new PlayerStats(uuid, lastName, totalWins, weeklyWins, bestTimeMs, lastWinAt, optOut, true);
    }

    public UUID uuid() {
        return this.uuid;
    }

    public synchronized String lastName() {
        return this.lastName;
    }

    public synchronized void setLastName(final String lastName) {
        this.lastName = lastName;
    }

    public synchronized int totalWins() {
        return this.totalWins;
    }

    public synchronized int weeklyWins() {
        return this.weeklyWins;
    }

    public synchronized long bestTimeMs() {
        return this.bestTimeMs;
    }

    public synchronized long lastWinAt() {
        return this.lastWinAt;
    }

    public synchronized boolean isOptOut() {
        return this.optOut;
    }

    public synchronized void setOptOut(final boolean optOut) {
        this.optOut = optOut;
        this.optOutDirty = true;
    }

    public synchronized void recordWin(final long elapsedMs, final long nowMillis) {
        this.totalWins++;
        this.weeklyWins++;
        this.lastWinAt = nowMillis;
        if (this.bestTimeMs <= 0L || (elapsedMs > 0L && elapsedMs < this.bestTimeMs)) {
            this.bestTimeMs = elapsedMs;
        }
    }

    public synchronized void resetWeekly() {
        this.weeklyWins = 0;
    }

    /**
     * Hợp nhất dữ liệu đọc từ DB với các delta đã phát sinh trong RAM lúc vừa join.
     * Chống double-counting (chỉ merge đúng 1 lần) và không ghi đè trạng thái optOut vừa được /cg toggle.
     */
    public synchronized void mergeFromDb(final PlayerStats db) {
        if (this.loadedFromDb || db == null) {
            return;
        }
        this.loadedFromDb = true;
        this.totalWins += db.totalWins;
        this.weeklyWins += db.weeklyWins;
        if (db.bestTimeMs > 0L && (this.bestTimeMs <= 0L || db.bestTimeMs < this.bestTimeMs)) {
            this.bestTimeMs = db.bestTimeMs;
        }
        if (db.lastWinAt > this.lastWinAt) {
            this.lastWinAt = db.lastWinAt;
        }
        if (!this.optOutDirty) {
            this.optOut = db.optOut;
        }
    }
}
