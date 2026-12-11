package vn.soramc.chatgames.command;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import vn.soramc.chatgames.SoraChatGamesPlugin;
import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.config.PluginConfig;
import vn.soramc.chatgames.model.GameModeType;
import vn.soramc.chatgames.model.PlayerStats;
import vn.soramc.chatgames.storage.DatabaseManager;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

public final class ChatGamesCommand implements CommandExecutor, TabCompleter {

    private final SoraChatGamesPlugin plugin;

    public ChatGamesCommand(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(
            final @NotNull CommandSender sender,
            final @NotNull Command command,
            final @NotNull String label,
            final @NotNull String[] args
    ) {
        if (args.length == 0 || "help".equalsIgnoreCase(args[0])) {
            sender.sendMessage(this.plugin.messages().get("help", false));
            return true;
        }

        final String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "toggle" -> handleToggle(sender);
            case "top" -> handleTopGui(sender, args);
            case "tops", "trangnguyen", "bxh" -> handleTopsChat(sender, args);
            case "claim" -> handleClaim(sender);
            case "stats" -> handleStats(sender);
            case "start" -> handleStart(sender, args);
            case "stop" -> handleStop(sender);
            case "reload" -> handleReload(sender);
            case "ai" -> handleAi(sender, args);
            default -> sender.sendMessage(this.plugin.messages().get("help", false));
        }
        return true;
    }

    private void handleToggle(final CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(this.plugin.messages().get("player-only", true));
            return;
        }
        if (!player.hasPermission("sorachatgames.toggle")) {
            player.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        final boolean optedOut = this.plugin.database().toggleOptOut(player.getUniqueId(), player.getName());
        player.sendMessage(this.plugin.messages().get(optedOut ? "toggle-off" : "toggle-on", true));
    }

    private void handleTopGui(final CommandSender sender, final String[] args) {
        if (!(sender instanceof Player player)) {
            handleTopsChat(sender, args);
            return;
        }
        if (!player.hasPermission("sorachatgames.top")) {
            player.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        if (args.length >= 2 && ("fastest".equalsIgnoreCase(args[1]) || "speed".equalsIgnoreCase(args[1]) || "tocdo".equalsIgnoreCase(args[1]))) {
            handleTopsChat(sender, args);
            return;
        }
        final boolean allTime = args.length >= 2
                && ("alltime".equalsIgnoreCase(args[1]) || "all".equalsIgnoreCase(args[1]) || "tong".equalsIgnoreCase(args[1]));
        this.plugin.topGui().open(player, allTime);
    }

    private void handleTopsChat(final CommandSender sender, final String[] args) {
        if (!sender.hasPermission("sorachatgames.top")) {
            sender.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        final String boardType = (args.length >= 2) ? args[1].toLowerCase(Locale.ROOT) : "weekly";
        final DatabaseManager db = this.plugin.database();
        final MessageManager mm = this.plugin.messages();

        final List<DatabaseManager.LeaderboardEntry> list;
        final String headerTitle;
        final boolean isFastest;
        final boolean isAllTime;

        switch (boardType) {
            case "alltime", "all", "tong", "total" -> {
                list = db.cachedTopAllTime();
                headerTitle = "Bảng Trạng Nguyên (Tổng)";
                isFastest = false;
                isAllTime = true;
            }
            case "fastest", "speed", "tocdo" -> {
                list = db.cachedTopFastest();
                headerTitle = "Bảng Tốc Độ Nhanh Nhất";
                isFastest = true;
                isAllTime = false;
            }
            default -> {
                list = db.cachedTopWeekly();
                headerTitle = "Bảng Trạng Nguyên (Tuần)";
                isFastest = false;
                isAllTime = false;
            }
        }

        sender.sendMessage(mm.get("tops-header", false, "{board_title}", headerTitle));
        if (list.isEmpty()) {
            sender.sendMessage(mm.get("tops-empty", false));
        } else {
            for (int i = 0; i < list.size(); i++) {
                final int rank = i + 1;
                final DatabaseManager.LeaderboardEntry e = list.get(i);
                final String metric = isFastest
                        ? MessageManager.formatSeconds(e.bestTimeMs()) + "s"
                        : (isAllTime ? e.totalWins() : e.weeklyWins()) + " thắng";
                sender.sendMessage(mm.get(
                        "tops-line",
                        false,
                        "{rank}", String.valueOf(rank),
                        "{scholar_title}", DatabaseManager.scholarColoredTitleForRank(rank),
                        "{player}", MessageManager.escape(e.name()),
                        "{metric}", metric
                ));
            }
        }
        sender.sendMessage(mm.get("tops-footer", false));
    }

    private void handleClaim(final CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(this.plugin.messages().get("player-only", true));
            return;
        }
        if (!player.hasPermission("sorachatgames.claim")) {
            player.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        this.plugin.rewards().executeClaim(player);
    }

    private void handleStats(final CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(this.plugin.messages().get("player-only", true));
            return;
        }
        if (!player.hasPermission("sorachatgames.stats")) {
            player.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        final DatabaseManager db = this.plugin.database();
        final PlayerStats stats = db.getOnlineStats(player.getUniqueId(), player.getName());
        final String bestStr = stats.bestTimeMs() > 0L ? MessageManager.formatSeconds(stats.bestTimeMs()) + "s" : "--";
        final int wRank = db.findRankInCached(db.cachedTopWeekly(), player.getUniqueId());
        final String scholarTitle = DatabaseManager.scholarColoredTitleForRank(
                wRank > 0 ? wRank : db.findRankInCached(db.cachedTopAllTime(), player.getUniqueId()));
        db.countPendingRewardsAsync(player.getUniqueId()).thenAccept(pending ->
                this.plugin.runSyncSafely(() -> {
                    if (!player.isOnline()) return;
                    player.sendMessage(this.plugin.messages().get(
                            "stats-view",
                            false,
                            "{scholar_title}", scholarTitle,
                            "{wins}", String.valueOf(stats.totalWins()),
                            "{weekly_wins}", String.valueOf(stats.weeklyWins()),
                            "{best_time}", bestStr,
                            "{pending}", String.valueOf(pending)
                    ));
                }));
    }

    private void handleStart(final CommandSender sender, final String[] args) {
        if (!sender.hasPermission("sorachatgames.start")) {
            sender.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        if (args.length < 2) {
            sender.sendMessage(this.plugin.messages().parse("<yellow>Dùng: /cg start <chế_độ> [common|silver|gold|jackpot]</yellow>"));
            return;
        }
        final Optional<GameModeType> opt = GameModeType.parse(args[1]);
        if (opt.isEmpty()) {
            final String modes = Arrays.stream(GameModeType.values()).map(GameModeType::id).collect(Collectors.joining(", "));
            sender.sendMessage(this.plugin.messages().get("unknown-mode", true, "{mode}", MessageManager.escape(args[1]), "{modes}", modes));
            return;
        }
        String forcedTier = null;
        if (args.length >= 3) {
            if (this.plugin.pluginConfig().findTierById(args[2]) == null) {
                final String validTiers = this.plugin.pluginConfig().rewardTiers().stream()
                        .map(PluginConfig.RewardTier::id)
                        .collect(Collectors.joining(", "));
                sender.sendMessage(this.plugin.messages().parse(
                        "<red>Không tìm thấy bậc thưởng <white>" + MessageManager.escape(args[2])
                                + "</white>. Bậc hợp lệ: <yellow>" + validTiers + "</yellow></red>"));
                return;
            }
            forcedTier = args[2];
        }
        if (!this.plugin.gameManager().startRoundManual(opt.get(), forcedTier)) {
            sender.sendMessage(this.plugin.messages().get("game-already-running", true));
            return;
        }
        sender.sendMessage(this.plugin.messages().get("game-started", true, "{mode}", opt.get().defaultTitle()));
    }

    private void handleStop(final CommandSender sender) {
        if (!sender.hasPermission("sorachatgames.stop")) {
            sender.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        if (!this.plugin.gameManager().stopActiveRound(true)) {
            sender.sendMessage(this.plugin.messages().get("no-active-game", true));
        }
    }

    private void handleReload(final CommandSender sender) {
        if (!sender.hasPermission("sorachatgames.reload")) {
            sender.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        if (this.plugin.reloadAllConfigs()) {
            sender.sendMessage(this.plugin.messages().get("reloaded", true));
        } else {
            sender.sendMessage(this.plugin.messages().get("reload-failed", true));
        }
    }

    private void handleAi(final CommandSender sender, final String[] args) {
        if (!sender.hasPermission("sorachatgames.ai")) {
            sender.sendMessage(this.plugin.messages().get("no-permission", true));
            return;
        }
        if (args.length < 4 || !"generate".equalsIgnoreCase(args[1])) {
            sender.sendMessage(this.plugin.messages().parse(
                    "<yellow>Dùng: /cg ai generate <multiple-choice|trivia|fill-blank|unscramble> <số_lượng> [chủ_đề]</yellow>"));
            return;
        }
        final Optional<GameModeType> opt = GameModeType.parse(args[2]);
        if (opt.isEmpty()) {
            sender.sendMessage(this.plugin.messages().parse("<red>Chế độ không hợp lệ: " + MessageManager.escape(args[2]) + "</red>"));
            return;
        }
        final int count;
        try {
            count = Integer.parseInt(args[3]);
        } catch (final NumberFormatException ex) {
            sender.sendMessage(this.plugin.messages().parse("<red>Số lượng phải là số nguyên!</red>"));
            return;
        }
        final String topic = args.length > 4
                ? String.join(" ", Arrays.copyOfRange(args, 4, args.length))
                : "";
        this.plugin.aiGenerator().generateAsync(sender, opt.get(), count, topic);
    }

    @Override
    public @Nullable List<String> onTabComplete(
            final @NotNull CommandSender sender,
            final @NotNull Command command,
            final @NotNull String alias,
            final @NotNull String[] args
    ) {
        if (args.length == 1) {
            final List<String> subs = new java.util.ArrayList<>(List.of("help", "toggle", "top", "tops", "trangnguyen", "claim", "stats"));
            if (sender.hasPermission("sorachatgames.start")) subs.add("start");
            if (sender.hasPermission("sorachatgames.stop")) subs.add("stop");
            if (sender.hasPermission("sorachatgames.reload")) subs.add("reload");
            if (sender.hasPermission("sorachatgames.ai")) subs.add("ai");
            return filterPrefix(subs, args[0]);
        }
        if (args.length == 2 && ("tops".equalsIgnoreCase(args[0]) || "trangnguyen".equalsIgnoreCase(args[0])
                || "bxh".equalsIgnoreCase(args[0]) || "top".equalsIgnoreCase(args[0]))) {
            return filterPrefix(List.of("weekly", "alltime", "fastest"), args[1]);
        }
        if (args.length == 2 && "start".equalsIgnoreCase(args[0]) && sender.hasPermission("sorachatgames.start")) {
            return filterPrefix(Arrays.stream(GameModeType.values()).map(GameModeType::id).toList(), args[1]);
        }
        if (args.length == 3 && "start".equalsIgnoreCase(args[0]) && sender.hasPermission("sorachatgames.start")) {
            final List<String> tierIds = this.plugin.pluginConfig().rewardTiers().stream()
                    .map(PluginConfig.RewardTier::id)
                    .toList();
            return filterPrefix(tierIds, args[2]);
        }
        if (args.length == 2 && "ai".equalsIgnoreCase(args[0]) && sender.hasPermission("sorachatgames.ai")) {
            return filterPrefix(List.of("generate"), args[1]);
        }
        if (args.length == 3 && "ai".equalsIgnoreCase(args[0]) && "generate".equalsIgnoreCase(args[1])
                && sender.hasPermission("sorachatgames.ai")) {
            return filterPrefix(List.of("multiple-choice", "trivia", "fill-blank", "unscramble"), args[2]);
        }
        return List.of();
    }

    private static List<String> filterPrefix(final List<String> options, final String prefix) {
        final String lower = prefix.toLowerCase(Locale.ROOT);
        return options.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith(lower)).toList();
    }
}
