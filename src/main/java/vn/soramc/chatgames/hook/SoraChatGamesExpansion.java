package vn.soramc.chatgames.hook;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import vn.soramc.chatgames.SoraChatGamesPlugin;
import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.model.PlayerStats;
import vn.soramc.chatgames.storage.DatabaseManager;

import java.util.List;
import java.util.Locale;

/**
 * PlaceholderAPI expansion đọc hoàn toàn từ RAM cache (O(1), không bao giờ chặn Main Thread),
 * phục vụ trực tiếp tạo Bảng Trạng Nguyên trên DecentHolograms / FancyHolograms / TAB / Scoreboard.
 */
public final class SoraChatGamesExpansion extends PlaceholderExpansion {

    private final SoraChatGamesPlugin plugin;

    public SoraChatGamesExpansion(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "sorachatgames";
    }

    @Override
    public @NotNull String getAuthor() {
        return "SoraMC";
    }

    @Override
    public @NotNull String getVersion() {
        return this.plugin.getPluginMeta().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public @Nullable String onRequest(final OfflinePlayer player, final @NotNull String params) {
        final String key = params.toLowerCase(Locale.ROOT);
        if (key.startsWith("top_")) {
            return resolveTopPlaceholder(key);
        }

        if (player == null) {
            return switch (key) {
                case "best_time", "rank_weekly", "rank_alltime" -> "--";
                case "title" -> "Sĩ Tử";
                default -> "0";
            };
        }

        final DatabaseManager db = this.plugin.database();
        if ("rank_weekly".equals(key)) {
            final int rank = db.findRankInCached(db.cachedTopWeekly(), player.getUniqueId());
            return rank > 0 ? "#" + rank : "--";
        }
        if ("rank_alltime".equals(key)) {
            final int rank = db.findRankInCached(db.cachedTopAllTime(), player.getUniqueId());
            return rank > 0 ? "#" + rank : "--";
        }
        if ("title".equals(key)) {
            final int weeklyRank = db.findRankInCached(db.cachedTopWeekly(), player.getUniqueId());
            if (weeklyRank > 0) {
                return DatabaseManager.scholarTitleForRank(weeklyRank);
            }
            final int allRank = db.findRankInCached(db.cachedTopAllTime(), player.getUniqueId());
            return DatabaseManager.scholarTitleForRank(allRank);
        }

        final PlayerStats stats = db.peekOnlineStats(player.getUniqueId());
        if (stats == null) {
            return switch (key) {
                case "wins", "weekly_wins" -> "0";
                case "best_time" -> "--";
                default -> null;
            };
        }
        return switch (key) {
            case "wins" -> String.valueOf(stats.totalWins());
            case "weekly_wins" -> String.valueOf(stats.weeklyWins());
            case "best_time" -> stats.bestTimeMs() > 0L ? MessageManager.formatSeconds(stats.bestTimeMs()) + "s" : "--";
            default -> null;
        };
    }

    private String resolveTopPlaceholder(final String key) {
        final String[] parts = key.split("_");
        final DatabaseManager db = this.plugin.database();

        if (parts.length == 4) {
            final String boardType = parts[1];
            final String field = parts[2];
            final int rank = parseRank(parts[3]);
            if (rank < 1 || rank > 10) return "";

            final boolean isFastest = "fastest".equals(boardType) || "speed".equals(boardType) || "time".equals(boardType);
            final List<DatabaseManager.LeaderboardEntry> board = switch (boardType) {
                case "weekly" -> db.cachedTopWeekly();
                case "alltime", "all", "total" -> db.cachedTopAllTime();
                case "fastest", "speed", "time" -> db.cachedTopFastest();
                default -> null;
            };
            if (board == null) return "";

            if ("title".equals(field)) {
                return DatabaseManager.scholarTitleForRank(rank);
            }
            if (rank > board.size()) {
                return switch (field) {
                    case "name" -> "---";
                    case "wins" -> "0";
                    case "time" -> "--";
                    case "line" -> isFastest
                            ? "#" + rank + " --- - --"
                            : "#" + rank + " [" + DatabaseManager.scholarTitleForRank(rank) + "] ---";
                    default -> "";
                };
            }
            final DatabaseManager.LeaderboardEntry e = board.get(rank - 1);
            final String title = DatabaseManager.scholarTitleForRank(rank);
            final String timeStr = e.bestTimeMs() > 0L ? MessageManager.formatSeconds(e.bestTimeMs()) + "s" : "--";
            return switch (field) {
                case "name" -> e.name();
                case "wins" -> String.valueOf("weekly".equals(boardType) ? e.weeklyWins() : e.totalWins());
                case "time" -> timeStr;
                case "line" -> {
                    if (isFastest) {
                        yield "#" + rank + " " + e.name() + " - " + timeStr;
                    }
                    final int wins = "weekly".equals(boardType) ? e.weeklyWins() : e.totalWins();
                    yield "#" + rank + " [" + title + "] " + e.name() + " - " + wins + " thắng";
                }
                default -> "";
            };
        }

        if (parts.length == 3) {
            final int rank = parseRank(parts[1]);
            if (rank < 1 || rank > 10) return "";
            final String field = parts[2];
            if ("title".equals(field)) {
                return DatabaseManager.scholarTitleForRank(rank);
            }
            final List<DatabaseManager.LeaderboardEntry> top = db.cachedTopWeekly();
            if (rank > top.size()) {
                return switch (field) {
                    case "name" -> "---";
                    case "wins" -> "0";
                    case "line" -> "#" + rank + " [" + DatabaseManager.scholarTitleForRank(rank) + "] ---";
                    default -> "";
                };
            }
            final DatabaseManager.LeaderboardEntry e = top.get(rank - 1);
            return switch (field) {
                case "name" -> e.name();
                case "wins" -> String.valueOf(e.weeklyWins());
                case "line" -> "#" + rank + " [" + DatabaseManager.scholarTitleForRank(rank) + "] " + e.name() + " - " + e.weeklyWins() + " thắng";
                default -> "";
            };
        }
        return "";
    }

    private static int parseRank(final String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (final NumberFormatException ignored) {
            return -1;
        }
    }
}
