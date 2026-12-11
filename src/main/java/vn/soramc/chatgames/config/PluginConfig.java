package vn.soramc.chatgames.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import vn.soramc.chatgames.model.GameModeType;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Snapshot bất biến của config.yml để đọc an toàn từ mọi luồng (async chat, scheduler, main thread).
 * Hỗ trợ chu kỳ 6 phút (360s), cơ chế thưởng Money (50.000 - 500.000 tiền) HOẶC Vật phẩm Hiếm -> Cực Hiếm.
 */
public final class PluginConfig {

    public record RewardTier(
            String id,
            String displayName,
            int weight,
            double minMoney,
            double maxMoney,
            double moneyStep,
            double top2Ratio,
            double top3Ratio,
            double itemChance,
            String itemPool,
            double top2ItemChance,
            String top2ItemPool,
            double top3ItemChance,
            String top3ItemPool,
            int cooldownRounds,
            int maxPerDay,
            int minPlayers
    ) {
        public double rollTop1Money(final java.util.concurrent.ThreadLocalRandom rng) {
            if (this.maxMoney <= this.minMoney || this.moneyStep <= 0.0) {
                return Math.round(this.minMoney);
            }
            final long steps = Math.max(0L, (long) Math.floor((this.maxMoney - this.minMoney) / this.moneyStep));
            final long picked = steps > 0L ? rng.nextLong(steps + 1L) : 0L;
            return Math.min(this.maxMoney, Math.round(this.minMoney + picked * this.moneyStep));
        }

        public double amountForRank(final double top1Money, final int rank) {
            return switch (rank) {
                case 1 -> Math.round(top1Money);
                case 2 -> Math.round((top1Money * this.top2Ratio) / 1000.0) * 1000.0;
                case 3 -> Math.round((top1Money * this.top3Ratio) / 1000.0) * 1000.0;
                default -> 0.0;
            };
        }

        public double itemChanceForRank(final int rank) {
            return switch (rank) {
                case 1 -> this.itemChance;
                case 2 -> this.top2ItemChance;
                case 3 -> this.top3ItemChance;
                default -> 0.0;
            };
        }

        public String itemPoolForRank(final int rank) {
            return switch (rank) {
                case 1 -> this.itemPool;
                case 2 -> this.top2ItemPool;
                case 3 -> this.top3ItemPool;
                default -> "rare";
            };
        }
    }

    private final ZoneId timezone;
    private final boolean automaticGames;
    private final int intervalSeconds;
    private final int minPlayersItem;
    private final int activityWindowMinutes;

    private final boolean moneyEnabled;
    private final List<RewardTier> rewardTiers;
    private final double moneyGlobalDailyCap;
    private final int moneyMaxWinsPerPlayerPerDay;
    private final int moneyMaxWinsPerIpPerDay;
    private final int moneyMinPlaytimeMinutes;

    private final int defaultMaxWinnersPerRound;
    private final Map<GameModeType, Integer> maxWinnersByMode;
    private final int topWinnersWindowSeconds;
    private final boolean oneWinnerPerIpPerRound;
    private final int winAnnounceDelayTicks;
    private final int mcMaxAttempts;
    private final long wrongAnswerCooldownMs;
    private final Map<GameModeType, Integer> timeouts;
    private final Map<GameModeType, Integer> weights;

    private final boolean actionbarCountdown;
    private final boolean soundEnabled;
    private final String soundStart;
    private final String soundWin;
    private final String soundTimeout;
    private final float soundVolume;
    private final float soundPitch;

    private final boolean antiBotEnabled;
    private final long antiBotMcMinMs;
    private final long antiBotTypingBaseMs;
    private final long antiBotTypingPerCharMs;

    private final boolean aiEnabled;
    private final String aiApiUrl;
    private final String aiApiKey;
    private final String aiModel;
    private final int aiBatchSize;
    private final int aiTimeoutSeconds;
    private final boolean aiWriteToStaging;

    private final boolean debug;

    public PluginConfig(final FileConfiguration cfg) {
        final String tzName = cfg.getString("timezone", "Asia/Ho_Chi_Minh");
        ZoneId parsedTz;
        try {
            parsedTz = ZoneId.of(tzName);
        } catch (final Exception ex) {
            parsedTz = ZoneId.of("Asia/Ho_Chi_Minh");
        }
        this.timezone = parsedTz;

        this.automaticGames = cfg.getBoolean("scheduler.automatic-games", true);
        this.intervalSeconds = Math.max(30, cfg.getInt("scheduler.interval-seconds", 360));
        this.minPlayersItem = Math.max(1, cfg.getInt("scheduler.min-players-item", 3));
        this.activityWindowMinutes = Math.max(1, cfg.getInt("scheduler.activity-window-minutes", 5));

        this.moneyEnabled = cfg.getBoolean("money-reward.enabled", true);
        this.moneyGlobalDailyCap = Math.max(0.0, cfg.getDouble("money-reward.global-daily-cap", 0.0));
        this.moneyMaxWinsPerPlayerPerDay = Math.max(0, cfg.getInt("money-reward.max-wins-per-player-per-day", 0));
        this.moneyMaxWinsPerIpPerDay = Math.max(0, cfg.getInt("money-reward.max-wins-per-ip-per-day", 0));
        this.moneyMinPlaytimeMinutes = Math.max(0, cfg.getInt("money-reward.min-playtime-minutes", 0));

        final List<RewardTier> tiers = new ArrayList<>();
        final ConfigurationSection tiersSec = cfg.getConfigurationSection("money-reward.tiers");
        if (tiersSec != null) {
            for (final String key : tiersSec.getKeys(false)) {
                final ConfigurationSection sub = tiersSec.getConfigurationSection(key);
                if (sub == null) continue;
                final int weight = Math.max(0, sub.getInt("weight", 10));
                if (weight <= 0) continue;
                final double minMoney = Math.max(0.0, sub.getDouble("min-money", 50000.0));
                final double maxMoney = Math.max(minMoney, sub.getDouble("max-money", minMoney));
                final double step = Math.max(1000.0, sub.getDouble("money-step", 10000.0));
                final double top2Ratio = Math.min(1.0, Math.max(0.0, sub.getDouble("top2-ratio", 0.35)));
                final double top3Ratio = Math.min(1.0, Math.max(0.0, sub.getDouble("top3-ratio", 0.15)));
                final double itemChance = Math.min(1.0, Math.max(0.0, sub.getDouble("item-chance", 0.30)));
                final String itemPool = sub.getString("item-pool", "rare").trim().toLowerCase(Locale.ROOT);
                final double top2ItemChance = Math.min(1.0, Math.max(0.0, sub.getDouble("top2-item-chance", Math.min(0.30, itemChance * 0.7))));
                final String top2ItemPool = sub.getString("top2-item-pool", "rare").trim().toLowerCase(Locale.ROOT);
                final double top3ItemChance = Math.min(1.0, Math.max(0.0, sub.getDouble("top3-item-chance", Math.min(0.20, itemChance * 0.45))));
                final String top3ItemPool = sub.getString("top3-item-pool", "rare").trim().toLowerCase(Locale.ROOT);
                final int cooldownRounds = Math.max(0, sub.getInt("cooldown-rounds", 0));
                final int maxPerDay = Math.max(0, sub.getInt("max-per-day", 0));
                final int minPlayers = Math.max(1, sub.getInt("min-players", 1));
                final String displayName = sub.getString("display-name", "<green>Thường</green>");
                tiers.add(new RewardTier(
                        key.toLowerCase(Locale.ROOT), displayName, weight,
                        minMoney, maxMoney, step, top2Ratio, top3Ratio,
                        itemChance, itemPool,
                        top2ItemChance, top2ItemPool,
                        top3ItemChance, top3ItemPool,
                        cooldownRounds, maxPerDay, minPlayers
                ));
            }
        }
        if (tiers.isEmpty()) {
            tiers.add(new RewardTier("common", "<green>Thường</green>", 72, 50000, 80000, 10000, 0.35, 0.15, 0.30, "rare", 0.20, "rare", 0.15, "rare", 0, 0, 1));
            tiers.add(new RewardTier("silver", "<aqua>Bạc</aqua>", 20, 100000, 160000, 10000, 0.35, 0.15, 0.35, "rare", 0.25, "rare", 0.15, "rare", 1, 0, 1));
            tiers.add(new RewardTier("gold", "<gold><bold>Vàng</bold></gold>", 6, 220000, 320000, 20000, 0.35, 0.15, 0.45, "epic", 0.30, "rare", 0.20, "rare", 4, 0, 3));
            tiers.add(new RewardTier("jackpot", "<light_purple><bold>★ ĐỘC ĐẮC</bold></light_purple>", 2, 400000, 500000, 50000, 0.30, 0.15, 0.50, "mythic", 0.35, "epic", 0.25, "rare", 12, 3, 3));
        }
        this.rewardTiers = List.copyOf(tiers);

        this.defaultMaxWinnersPerRound = Math.min(3, Math.max(1, cfg.getInt("gameplay.max-winners-per-round", 3)));
        this.topWinnersWindowSeconds = Math.max(0, cfg.getInt("gameplay.top-winners-window-seconds", 12));
        this.oneWinnerPerIpPerRound = cfg.getBoolean("gameplay.one-winner-per-ip-per-round", true);
        this.winAnnounceDelayTicks = Math.max(1, cfg.getInt("gameplay.win-announce-delay-ticks", 2));
        this.mcMaxAttempts = Math.max(1, cfg.getInt("gameplay.multiple-choice-max-attempts", 1));
        this.wrongAnswerCooldownMs = Math.max(0L, cfg.getLong("gameplay.wrong-answer-cooldown-ms", 1500L));

        final Map<GameModeType, Integer> maxWinMap = new EnumMap<>(GameModeType.class);
        final Map<GameModeType, Integer> timeoutMap = new EnumMap<>(GameModeType.class);
        final Map<GameModeType, Integer> weightMap = new EnumMap<>(GameModeType.class);
        for (final GameModeType mode : GameModeType.values()) {
            final int defaultForMode = (mode == GameModeType.REACTION || mode == GameModeType.UNSCRAMBLE)
                    ? 1
                    : this.defaultMaxWinnersPerRound;
            final int modeWinners = cfg.getInt("gameplay.max-winners-per-mode." + mode.name(), defaultForMode);
            maxWinMap.put(mode, Math.min(3, Math.max(1, modeWinners)));
            timeoutMap.put(mode, Math.max(10, cfg.getInt("gameplay.timeouts." + mode.name(), 35)));
            weightMap.put(mode, Math.max(0, cfg.getInt("gameplay.weights." + mode.name(), 10)));
        }
        this.maxWinnersByMode = Map.copyOf(maxWinMap);
        this.timeouts = Map.copyOf(timeoutMap);
        this.weights = Map.copyOf(weightMap);

        this.actionbarCountdown = cfg.getBoolean("ux.actionbar-countdown", true);
        this.soundEnabled = cfg.getBoolean("ux.sound.enabled", true);
        this.soundStart = cfg.getString("ux.sound.start", "block.amethyst_block.chime");
        this.soundWin = cfg.getString("ux.sound.win", "entity.experience_orb.pickup");
        this.soundTimeout = cfg.getString("ux.sound.timeout", "block.note_block.bass");
        this.soundVolume = (float) cfg.getDouble("ux.sound.volume", 0.35);
        this.soundPitch = (float) cfg.getDouble("ux.sound.pitch", 1.1);

        this.antiBotEnabled = cfg.getBoolean("anti-bot.enabled", true);
        this.antiBotMcMinMs = Math.max(0L, cfg.getLong("anti-bot.multiple-choice-min-ms", 250L));
        this.antiBotTypingBaseMs = Math.max(0L, cfg.getLong("anti-bot.typing-base-ms", 450L));
        this.antiBotTypingPerCharMs = Math.max(0L, cfg.getLong("anti-bot.typing-per-char-ms", 55L));

        this.aiEnabled = cfg.getBoolean("ai-generator.enabled", false);
        this.aiApiUrl = cfg.getString("ai-generator.api-url", "");
        this.aiApiKey = cfg.getString("ai-generator.api-key", "");
        this.aiModel = cfg.getString("ai-generator.model", "gemini-2.5-flash");
        this.aiBatchSize = Math.min(50, Math.max(5, cfg.getInt("ai-generator.batch-size", 30)));
        this.aiTimeoutSeconds = Math.max(10, cfg.getInt("ai-generator.timeout-seconds", 45));
        this.aiWriteToStaging = cfg.getBoolean("ai-generator.write-to-staging", true);

        this.debug = cfg.getBoolean("debug", false);
    }

    public ZoneId timezone() { return this.timezone; }
    public boolean automaticGames() { return this.automaticGames; }
    public int intervalSeconds() { return this.intervalSeconds; }
    public int minPlayersItem() { return this.minPlayersItem; }
    public int activityWindowMinutes() { return this.activityWindowMinutes; }

    public boolean moneyEnabled() { return this.moneyEnabled; }
    public List<RewardTier> rewardTiers() { return this.rewardTiers; }
    public RewardTier findTierById(final String id) {
        if (id == null || id.isBlank()) return null;
        final String target = id.trim().toLowerCase(Locale.ROOT);
        for (final RewardTier t : this.rewardTiers) {
            if (t.id().equals(target)) {
                return t;
            }
        }
        return null;
    }
    public double moneyGlobalDailyCap() { return this.moneyGlobalDailyCap; }
    public int moneyMaxWinsPerPlayerPerDay() { return this.moneyMaxWinsPerPlayerPerDay; }
    public int moneyMaxWinsPerIpPerDay() { return this.moneyMaxWinsPerIpPerDay; }
    public int moneyMinPlaytimeMinutes() { return this.moneyMinPlaytimeMinutes; }

    public int maxWinnersForMode(final GameModeType mode) {
        return this.maxWinnersByMode.getOrDefault(mode, this.defaultMaxWinnersPerRound);
    }
    public int topWinnersWindowSeconds() { return this.topWinnersWindowSeconds; }
    public boolean oneWinnerPerIpPerRound() { return this.oneWinnerPerIpPerRound; }
    public int winAnnounceDelayTicks() { return this.winAnnounceDelayTicks; }
    public int mcMaxAttempts() { return this.mcMaxAttempts; }
    public long wrongAnswerCooldownMs() { return this.wrongAnswerCooldownMs; }
    public int timeoutSeconds(final GameModeType mode) { return this.timeouts.getOrDefault(mode, 35); }
    public int weight(final GameModeType mode) { return this.weights.getOrDefault(mode, 10); }

    public boolean actionbarCountdown() { return this.actionbarCountdown; }
    public boolean soundEnabled() { return this.soundEnabled; }
    public String soundStart() { return this.soundStart; }
    public String soundWin() { return this.soundWin; }
    public String soundTimeout() { return this.soundTimeout; }
    public float soundVolume() { return this.soundVolume; }
    public float soundPitch() { return this.soundPitch; }

    public boolean antiBotEnabled() { return this.antiBotEnabled; }
    public long antiBotMcMinMs() { return this.antiBotMcMinMs; }
    public long antiBotTypingBaseMs() { return this.antiBotTypingBaseMs; }
    public long antiBotTypingPerCharMs() { return this.antiBotTypingPerCharMs; }

    public boolean aiEnabled() { return this.aiEnabled; }
    public String aiApiUrl() { return this.aiApiUrl; }
    public String aiApiKey() { return this.aiApiKey; }
    public String aiModel() { return this.aiModel; }
    public int aiBatchSize() { return this.aiBatchSize; }
    public int aiTimeoutSeconds() { return this.aiTimeoutSeconds; }
    public boolean aiWriteToStaging() { return this.aiWriteToStaging; }

    public boolean debug() { return this.debug; }
}
