package vn.soramc.chatgames.game;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import vn.soramc.chatgames.SoraChatGamesPlugin;
import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.config.PluginConfig;
import vn.soramc.chatgames.config.RewardConfig;
import vn.soramc.chatgames.model.ActiveRound;
import vn.soramc.chatgames.model.GameModeType;
import vn.soramc.chatgames.model.QuestionEntry;

import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Điều phối toàn bộ vòng đời minigame: lập lịch tự động 6 phút/lần (360s), xoay vòng không lặp chế độ câu hỏi,
 * thưởng Money (50.000 - 500.000 tiền) HOẶC Vật phẩm Hiếm -> Cực Hiếm (chọn 1 trong 2, không cộng dồn gây lạm phát),
 * giảm dần theo Top 1-2-3 (hoặc chỉ 1 người tùy chế độ), bảo toàn quà qua /cg claim nếu rớt mạng giữa 12s chờ chốt,
 * và chặn tối đa 1 tài khoản / 1 IP mỗi ván.
 */
public final class GameManager {

    private final SoraChatGamesPlugin plugin;
    private final AtomicReference<ActiveRound> activeRound = new AtomicReference<>(null);
    private final ConcurrentHashMap<UUID, Long> lastActivityMillis = new ConcurrentHashMap<>();

    private final Deque<GameModeType> modeRotationQueue = new ArrayDeque<>();
    private GameModeType lastPlayedMode = null;

    private final Map<String, Integer> tierCooldownRemaining = new HashMap<>();

    private BukkitTask autoSchedulerTask;
    private boolean warnedLoopbackIp = false;

    public GameManager(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
    }

    public ActiveRound activeRound() {
        return this.activeRound.get();
    }

    public void markActive(final UUID uuid) {
        this.lastActivityMillis.put(uuid, System.currentTimeMillis());
    }

    public void clearActivity(final UUID uuid) {
        this.lastActivityMillis.remove(uuid);
    }

    public void startAutoScheduler() {
        stopAutoScheduler();
        this.modeRotationQueue.clear();
        final PluginConfig cfg = this.plugin.pluginConfig();
        if (!cfg.automaticGames()) {
            return;
        }
        final long ticks = cfg.intervalSeconds() * 20L;
        this.autoSchedulerTask = Bukkit.getScheduler().runTaskTimer(this.plugin, this::tryStartScheduledRound, ticks, ticks);
    }

    public void stopAutoScheduler() {
        if (this.autoSchedulerTask != null) {
            this.autoSchedulerTask.cancel();
            this.autoSchedulerTask = null;
        }
    }

    public void shutdown() {
        stopAutoScheduler();
        stopActiveRound(false);
    }

    private void tryStartScheduledRound() {
        if (this.activeRound.get() != null) {
            return;
        }
        final PluginConfig cfg = this.plugin.pluginConfig();
        final ActiveSnapshot snapshot = collectActivePlayers(cfg);
        if (snapshot.activeCount() < cfg.minPlayersItem()) {
            return;
        }

        final GameModeType mode = pickNextDistinctMode(cfg);
        if (mode == null) {
            return;
        }
        final PluginConfig.RewardTier tier = rollRewardTier(cfg, snapshot.activeCount(), null);
        if (!startRound(mode, tier, false)) {
            this.modeRotationQueue.addFirst(mode);
        }
    }

    public boolean startRoundManual(final GameModeType mode, final String forcedTierId) {
        if (this.activeRound.get() != null) {
            return false;
        }
        final PluginConfig cfg = this.plugin.pluginConfig();
        final PluginConfig.RewardTier forcedTier = (forcedTierId != null && !forcedTierId.isBlank())
                ? cfg.findTierById(forcedTierId)
                : null;
        final ActiveSnapshot snapshot = collectActivePlayers(cfg);
        final PluginConfig.RewardTier tier = forcedTier != null
                ? forcedTier
                : rollRewardTier(cfg, Math.max(snapshot.activeCount(), Bukkit.getOnlinePlayers().size()), null);
        return startRound(mode, tier, forcedTier != null);
    }

    private PluginConfig.RewardTier rollRewardTier(
            final PluginConfig cfg,
            final int activePlayers,
            final PluginConfig.RewardTier fallbackOverride
    ) {
        final List<PluginConfig.RewardTier> allTiers = cfg.rewardTiers();
        if (allTiers.isEmpty()) {
            return new PluginConfig.RewardTier("common", "<green>Thường</green>", 100, 50000, 80000, 10000, 0.35, 0.15, 0.30, "rare", 0.20, "rare", 0.15, "rare", 0, 0, 1);
        }

        final List<PluginConfig.RewardTier> eligible = new ArrayList<>(allTiers.size());
        long totalWeight = 0L;
        for (final PluginConfig.RewardTier t : allTiers) {
            if (activePlayers < t.minPlayers()) {
                continue;
            }
            if (this.tierCooldownRemaining.getOrDefault(t.id(), 0) > 0) {
                continue;
            }
            if (t.maxPerDay() > 0 && this.plugin.database().tierDailyCount(t.id(), cfg.timezone()) >= t.maxPerDay()) {
                continue;
            }
            eligible.add(t);
            totalWeight += t.weight();
        }

        if (eligible.isEmpty() || totalWeight <= 0L) {
            return fallbackOverride != null ? fallbackOverride : allTiers.get(0);
        }

        long r = ThreadLocalRandom.current().nextLong(totalWeight);
        for (final PluginConfig.RewardTier t : eligible) {
            r -= t.weight();
            if (r < 0L) {
                return t;
            }
        }
        return eligible.get(0);
    }

    private void updateTierCooldownsAfterRoll(final PluginConfig cfg, final PluginConfig.RewardTier chosen, final boolean manualOverride) {
        this.tierCooldownRemaining.replaceAll((id, rem) -> Math.max(0, rem - 1));
        this.tierCooldownRemaining.values().removeIf(rem -> rem <= 0);

        if (!manualOverride) {
            if (chosen.cooldownRounds() > 0) {
                this.tierCooldownRemaining.put(chosen.id(), chosen.cooldownRounds());
            }
            if (chosen.maxPerDay() > 0) {
                this.plugin.database().recordTierRoll(chosen.id(), cfg.timezone());
            }
        }
    }

    private boolean startRound(final GameModeType mode, final PluginConfig.RewardTier tier, final boolean manualOverride) {
        final PluginConfig cfg = this.plugin.pluginConfig();
        final QuestionEntry question = this.plugin.questionBank().nextQuestion(mode);
        final int timeoutSec = cfg.timeoutSeconds(mode);
        final int maxWinners = cfg.maxWinnersForMode(mode);
        final double top1Money = tier.rollTop1Money(ThreadLocalRandom.current());

        final ActiveRound round = new ActiveRound(
                question,
                tier,
                top1Money,
                timeoutSec,
                maxWinners,
                cfg.oneWinnerPerIpPerRound(),
                cfg.mcMaxAttempts(),
                cfg.wrongAnswerCooldownMs()
        );

        if (!this.activeRound.compareAndSet(null, round)) {
            return false;
        }
        this.lastPlayedMode = mode;
        updateTierCooldownsAfterRoll(cfg, tier, manualOverride);

        final String slotsNote = maxWinners > 1
                ? "Top 1-" + maxWinners + " giảm dần"
                : "Chỉ 1 người nhanh nhất";

        final boolean canWinMoney = cfg.moneyEnabled() && top1Money > 0.0 && tier.itemChance() < 0.999;
        final boolean canWinItem = tier.itemChance() > 0.0;
        final String itemBadge = "<aqua>Quà " + poolDisplayLabel(tier.itemPool()) + "</aqua>";
        final String moneyBadge = "<gold>" + MessageManager.formatMoney(top1Money) + " tiền</gold>";

        final String prizeNote;
        if (canWinMoney && canWinItem) {
            prizeNote = moneyBadge + " <gray>hoặc</gray> " + itemBadge;
        } else if (canWinItem) {
            prizeNote = itemBadge;
        } else if (canWinMoney) {
            prizeNote = moneyBadge;
        } else {
            prizeNote = "<aqua>Điểm Bảng Trạng Nguyên</aqua>";
        }

        final MessageManager mm = this.plugin.messages();
        final Component startMsg = mm.get(
                "round-start",
                false,
                "{title}", mode.defaultTitle(),
                "{tier}", tier.displayName(),
                "{prize}", prizeNote,
                "{prompt}", question.prompt(),
                "{timeout}", String.valueOf(timeoutSec),
                "{slots_note}", slotsNote
        );
        broadcastToParticipants(startMsg, cfg.soundStart());

        final BukkitTask timeoutTask = Bukkit.getScheduler().runTaskLater(
                this.plugin, () -> finishRoundMainThread(round), timeoutSec * 20L);

        BukkitTask hintTask = null;
        if (question.hint() != null && !question.hint().isBlank()) {
            hintTask = Bukkit.getScheduler().runTaskLater(this.plugin, () -> {
                if (!round.isClosed() && this.activeRound.get() == round) {
                    broadcastToParticipants(mm.get("round-hint", true, "{hint}", MessageManager.escape(question.hint())), null);
                }
            }, (timeoutSec / 2L) * 20L);
        }

        BukkitTask actionbarTask = null;
        if (cfg.actionbarCountdown()) {
            actionbarTask = Bukkit.getScheduler().runTaskTimer(this.plugin, () -> {
                if (round.isClosed() || this.activeRound.get() != round) {
                    round.cancelTasks();
                    return;
                }
                final long elapsedSec = (System.currentTimeMillis() - round.startedAtMillis()) / 1000L;
                final long remaining = Math.max(0L, timeoutSec - elapsedSec);
                final Component bar = mm.get(
                        "actionbar-timer",
                        false,
                        "{title}", mode.defaultTitle(),
                        "{seconds}", String.valueOf(remaining)
                );
                for (final Player p : Bukkit.getOnlinePlayers()) {
                    if (!this.plugin.database().isOptedOut(p.getUniqueId())) {
                        p.sendActionBar(bar);
                    }
                }
            }, 0L, 20L);
        }

        round.attachTasks(timeoutTask, hintTask, actionbarTask);
        return true;
    }

    private static String poolDisplayLabel(final String poolName) {
        if (poolName == null) return "Hiếm";
        return switch (poolName.toLowerCase(Locale.ROOT)) {
            case "mythic" -> "Cực Hiếm";
            case "epic" -> "Sử Thi";
            default -> "Hiếm";
        };
    }

    public void onPartialWinnerAsync(final ActiveRound round, final ActiveRound.WinnerEntry winner, final int remainingSlots) {
        this.plugin.runSyncSafely(() -> {
            final PluginConfig cfg = this.plugin.pluginConfig();
            final MessageManager mm = this.plugin.messages();
            final String timeStr = MessageManager.formatSeconds(winner.elapsedMillis());

            final Player p = Bukkit.getPlayer(winner.playerId());
            if (p != null && p.isOnline()) {
                p.sendMessage(mm.get(
                        "round-winner-locked",
                        true,
                        "{rank}", String.valueOf(winner.rank()),
                        "{time}", timeStr
                ));
                if (cfg.soundEnabled()) {
                    final Sound s = resolveSound(cfg.soundWin());
                    if (s != null) {
                        p.playSound(p.getLocation(), s, cfg.soundVolume(), cfg.soundPitch());
                    }
                }
            }

            if (!round.isClosed() && this.activeRound.get() == round) {
                final String slotMsgKey = (winner.rank() == 1) ? "round-slot-top1-taken" : "round-slot-taken";
                broadcastToParticipants(mm.get(
                        slotMsgKey,
                        true,
                        "{player}", MessageManager.escape(winner.playerName()),
                        "{rank}", String.valueOf(winner.rank()),
                        "{time}", timeStr,
                        "{remaining}", String.valueOf(remainingSlots)
                ), null);

                if (winner.rank() == 1 && cfg.topWinnersWindowSeconds() > 0) {
                    final BukkitTask bonusTask = Bukkit.getScheduler().runTaskLater(
                            this.plugin,
                            () -> finishRoundMainThread(round),
                            cfg.topWinnersWindowSeconds() * 20L
                    );
                    round.attachBonusWindowTask(bonusTask);
                }
            }
        });
    }

    public void onRoundCompletedAsync(final ActiveRound round) {
        if (!this.activeRound.compareAndSet(round, null)) {
            return;
        }
        final PluginConfig cfg = this.plugin.pluginConfig();
        final boolean scheduled = this.plugin.runSyncLaterSafely(() -> {
            round.cancelTasks();
            settleWinnersMainThread(round);
        }, cfg.winAnnounceDelayTicks());
        if (!scheduled) {
            round.cancelTasks();
        }
    }

    private void finishRoundMainThread(final ActiveRound round) {
        if (!round.close()) {
            return;
        }
        if (!this.activeRound.compareAndSet(round, null)) {
            return;
        }
        final List<ActiveRound.WinnerEntry> winners = round.winnersSnapshot();
        if (winners.isEmpty()) {
            final PluginConfig cfg = this.plugin.pluginConfig();
            final Component msg = this.plugin.messages().get(
                    "round-timeout",
                    true,
                    "{answer}", MessageManager.escape(round.question().displayAnswer())
            );
            broadcastToParticipants(msg, cfg.soundTimeout());
        } else {
            settleWinnersMainThread(round);
        }
    }

    private void settleWinnersMainThread(final ActiveRound round) {
        final List<ActiveRound.WinnerEntry> winners = round.winnersSnapshot();
        if (winners.isEmpty()) {
            return;
        }

        final PluginConfig cfg = this.plugin.pluginConfig();
        final RewardConfig rewardCfg = this.plugin.rewardConfig();
        final MessageManager mm = this.plugin.messages();
        final QuestionEntry q = round.question();
        final PluginConfig.RewardTier tier = round.rewardTier();

        final String rawDisplayAnswer = (q.mode() == GameModeType.WORD_MATCH)
                ? winners.get(0).winningText()
                : q.displayAnswer();
        final String safeAnswer = MessageManager.escape(rawDisplayAnswer);

        final List<Component> summaryLines = new ArrayList<>(winners.size() + 1);
        summaryLines.add(mm.get(
                "round-summary-header",
                true,
                "{answer}", safeAnswer,
                "{tier}", tier.displayName()
        ));

        final ThreadLocalRandom rng = ThreadLocalRandom.current();

        for (final ActiveRound.WinnerEntry w : winners) {
            final String safeName = MessageManager.escape(w.playerName());
            final String timeStr = MessageManager.formatSeconds(w.elapsedMillis());
            final boolean isTop1 = (w.rank() == 1);

            checkAntiBotAlert(cfg, w.playerName(), q, w.winningText(), w.winningText(), w.elapsedMillis());
            this.plugin.database().recordWinAsync(w.playerId(), w.playerName(), w.elapsedMillis());

            final double rankMoney = cfg.moneyEnabled() ? tier.amountForRank(round.top1Money(), w.rank()) : 0.0;
            final double rankItemChance = tier.itemChanceForRank(w.rank());
            final String ip = (w.ip() != null && !w.ip().isEmpty()) ? w.ip() : extractIp(Bukkit.getPlayer(w.playerId()));

            // Kiểm tra điều kiện nhận thưởng (giới hạn ngày / IP / giờ chơi)
            final String denyReason = evaluateRewardEligibilityMainThread(cfg, w.playerId(), ip);
            if (denyReason != null) {
                summaryLines.add(mm.get(
                        "round-summary-denied-line",
                        false,
                        "{rank}", String.valueOf(w.rank()),
                        "{player}", safeName,
                        "{time}", timeStr,
                        "{reason}", MessageManager.escape(denyReason)
                ));
                continue;
            }

            // Mỗi người thắng quay nhận TIỀN hoặc VẬT PHẨM (1 trong 2, không cộng dồn)
            final boolean rollItem;
            if (rankMoney <= 0.0) {
                rollItem = rankItemChance > 0.0;
            } else if (rankItemChance >= 0.999) {
                rollItem = true;
            } else if (rankItemChance <= 0.0) {
                rollItem = false;
            } else {
                rollItem = rng.nextDouble() < rankItemChance;
            }

            if (rollItem) {
                final RewardConfig.ItemRewardSpec wonItem = rewardCfg.rollFromPool(tier.itemPoolForRank(w.rank()));
                if (wonItem != null) {
                    this.plugin.rewards().giveItemOrStoreMainThread(
                            w.playerId(),
                            wonItem,
                            "Top " + w.rank() + " " + q.mode().defaultTitle()
                    );
                    // Ghi nhận 1 lượt nhận thưởng (amount=0) để tôn trọng max-wins-per-player/ip-per-day nếu admin bật
                    this.plugin.database().recordMoneyWin(w.playerId(), ip, 0.0, cfg.timezone());
                    summaryLines.add(mm.get(
                            isTop1 ? "round-summary-top1-item" : "round-summary-item-line",
                            false,
                            "{rank}", String.valueOf(w.rank()),
                            "{player}", safeName,
                            "{time}", timeStr,
                            "{item}", MessageManager.escape(wonItem.plainLabel())
                    ));
                    continue;
                }
            }

            if (rankMoney <= 0.0) {
                summaryLines.add(mm.get(
                        "round-summary-denied-line",
                        false,
                        "{rank}", String.valueOf(w.rank()),
                        "{player}", safeName,
                        "{time}", timeStr,
                        "{reason}", "ghi điểm Bảng Trạng Nguyên"
                ));
                continue;
            }

            // Kiểm tra quỹ tiền toàn server theo ngày CHỈ cho nhánh nhận TIỀN (không chặn người quay trúng Vật Phẩm)
            if (cfg.moneyGlobalDailyCap() > 0.0
                    && this.plugin.database().dailyMoneySpent(cfg.timezone()) + rankMoney > cfg.moneyGlobalDailyCap()) {
                summaryLines.add(mm.get(
                        "round-summary-denied-line",
                        false,
                        "{rank}", String.valueOf(w.rank()),
                        "{player}", safeName,
                        "{time}", timeStr,
                        "{reason}", "đã hết quỹ tiền hôm nay"
                ));
                continue;
            }

            // Nhánh nhận TIỀN (trực tiếp qua Vault hoặc cất an toàn vào /cg claim nếu rớt mạng / Vault chưa sẵn sàng)
            this.plugin.database().recordMoneyWin(w.playerId(), ip, rankMoney, cfg.timezone());

            final Player onlinePlayer = Bukkit.getPlayer(w.playerId());
            final String moneyStr = MessageManager.formatMoney(rankMoney);
            if (onlinePlayer != null && onlinePlayer.isOnline()
                    && this.plugin.isEconomyReady()
                    && this.plugin.rewards().depositMoneyMainThread(w.playerId(), rankMoney)) {
                summaryLines.add(mm.get(
                        isTop1 ? "round-summary-top1-money" : "round-summary-money-line",
                        false,
                        "{rank}", String.valueOf(w.rank()),
                        "{player}", safeName,
                        "{time}", timeStr,
                        "{money}", moneyStr
                ));
            } else {
                this.plugin.database().addPendingMoneyAsync(
                        w.playerId(), rankMoney, "Top " + w.rank() + " " + q.mode().defaultTitle());
                summaryLines.add(mm.get(
                        "round-summary-stored-money-line",
                        false,
                        "{rank}", String.valueOf(w.rank()),
                        "{player}", safeName,
                        "{time}", timeStr,
                        "{money}", moneyStr
                ));
            }
        }

        broadcastLinesToParticipants(summaryLines, cfg.soundWin());
    }

    private String evaluateRewardEligibilityMainThread(
            final PluginConfig cfg,
            final UUID uuid,
            final String ip
    ) {
        final var db = this.plugin.database();
        final var tz = cfg.timezone();
        if (cfg.moneyMaxWinsPerPlayerPerDay() > 0 && db.playerDailyMoneyWins(uuid, tz) >= cfg.moneyMaxWinsPerPlayerPerDay()) {
            return "đã đạt giới hạn nhận thưởng hôm nay";
        }
        if (cfg.moneyMaxWinsPerIpPerDay() > 0 && ip != null && !ip.isEmpty() && db.ipDailyMoneyWins(ip, tz) >= cfg.moneyMaxWinsPerIpPerDay()) {
            return "IP đã đạt giới hạn nhận thưởng hôm nay";
        }

        final Player player = Bukkit.getPlayer(uuid);
        final int minMinutes = cfg.moneyMinPlaytimeMinutes();
        final long requiredTicks = minMinutes * 1200L;
        if (requiredTicks > 0L && player != null && player.isOnline()
                && player.getStatistic(Statistic.PLAY_ONE_MINUTE) < requiredTicks) {
            final String durationLabel = minMinutes >= 60
                    ? (minMinutes / 60) + "h chơi"
                    : minMinutes + " phút chơi";
            return "tài khoản dưới " + durationLabel;
        }
        return null;
    }

    public boolean stopActiveRound(final boolean notify) {
        final ActiveRound current = this.activeRound.getAndSet(null);
        if (current == null) {
            return false;
        }
        current.close();
        if (notify) {
            broadcastToParticipants(this.plugin.messages().get("game-stopped", true), null);
        }
        return true;
    }

    private GameModeType pickNextDistinctMode(final PluginConfig cfg) {
        this.modeRotationQueue.removeIf(mode ->
                cfg.weight(mode) <= 0 || !this.plugin.questionBank().isModeReady(mode));

        if (this.modeRotationQueue.isEmpty()) {
            refillModeRotationQueue(cfg);
        }
        if (this.modeRotationQueue.isEmpty()) {
            return null;
        }

        if (this.modeRotationQueue.peekFirst() == this.lastPlayedMode) {
            if (this.modeRotationQueue.size() > 1) {
                final GameModeType deferred = this.modeRotationQueue.pollFirst();
                this.modeRotationQueue.addLast(deferred);
            } else {
                this.modeRotationQueue.clear();
                refillModeRotationQueue(cfg);
            }
        }

        return this.modeRotationQueue.pollFirst();
    }

    private void refillModeRotationQueue(final PluginConfig cfg) {
        final List<GameModeType> pool = new ArrayList<>();
        for (final GameModeType mode : GameModeType.values()) {
            if (cfg.weight(mode) > 0 && this.plugin.questionBank().isModeReady(mode)) {
                pool.add(mode);
            }
        }
        if (pool.isEmpty()) {
            return;
        }

        final List<GameModeType> cycle = new ArrayList<>(pool.size());
        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        while (!pool.isEmpty()) {
            long totalWeight = 0L;
            for (final GameModeType m : pool) {
                totalWeight += cfg.weight(m);
            }
            long r = rng.nextLong(totalWeight);
            int chosenIdx = 0;
            for (int i = 0; i < pool.size(); i++) {
                r -= cfg.weight(pool.get(i));
                if (r < 0) {
                    chosenIdx = i;
                    break;
                }
            }
            cycle.add(pool.remove(chosenIdx));
        }

        if (cycle.size() > 1 && cycle.get(0) == this.lastPlayedMode) {
            final int swapIdx = 1 + rng.nextInt(cycle.size() - 1);
            final GameModeType first = cycle.get(0);
            cycle.set(0, cycle.get(swapIdx));
            cycle.set(swapIdx, first);
        }

        this.modeRotationQueue.addAll(cycle);
    }

    private record ActiveSnapshot(int activeCount, int uniqueActiveIps) {
    }

    private ActiveSnapshot collectActivePlayers(final PluginConfig cfg) {
        final long cutoff = System.currentTimeMillis() - (cfg.activityWindowMinutes() * 60_000L);
        int active = 0;
        int loopbackCount = 0;
        final Set<String> uniqueIps = new HashSet<>();

        for (final Player p : Bukkit.getOnlinePlayers()) {
            if (this.plugin.database().isOptedOut(p.getUniqueId())) {
                continue;
            }
            final Long lastAct = this.lastActivityMillis.get(p.getUniqueId());
            if (lastAct == null || lastAct < cutoff) {
                continue;
            }
            active++;
            final String ip = extractIp(p);
            if ("127.0.0.1".equals(ip) || "0:0:0:0:0:0:0:1".equals(ip) || "::1".equals(ip)) {
                loopbackCount++;
            } else if (!ip.isEmpty()) {
                uniqueIps.add(ip);
            }
        }

        if (active >= 3 && loopbackCount == active && !this.warnedLoopbackIp) {
            this.warnedLoopbackIp = true;
            this.plugin.getLogger().warning(
                    "Phát hiện toàn bộ người chơi mang IP loopback (127.0.0.1)! " +
                            "Hãy kiểm tra lại Velocity player-info-forwarding để chặn trùng IP hoạt động chính xác.");
        }

        final int effectiveUniqueIps = uniqueIps.isEmpty() ? active : uniqueIps.size();
        return new ActiveSnapshot(active, effectiveUniqueIps);
    }

    private void checkAntiBotAlert(
            final PluginConfig cfg,
            final String winnerName,
            final QuestionEntry q,
            final String displayAnswer,
            final String typedText,
            final long elapsedMs
    ) {
        if (!cfg.antiBotEnabled()) return;
        final int typedLength = (typedText != null && !typedText.isEmpty())
                ? typedText.trim().length()
                : q.referenceAnswerLength();
        final long threshold = q.isMultipleChoice()
                ? cfg.antiBotMcMinMs()
                : cfg.antiBotTypingBaseMs() + (typedLength * cfg.antiBotTypingPerCharMs());

        if (elapsedMs < threshold) {
            final Component alert = this.plugin.messages().get(
                    "staff-bot-alert",
                    true,
                    "{player}", MessageManager.escape(winnerName),
                    "{mode}", q.mode().defaultTitle(),
                    "{ms}", String.valueOf(elapsedMs),
                    "{answer}", MessageManager.escape(displayAnswer)
            );
            this.plugin.getLogger().warning("[Anti-Bot Alert] " + winnerName + " solved " + q.mode() + " in " + elapsedMs + "ms");
            for (final Player p : Bukkit.getOnlinePlayers()) {
                if (p.hasPermission("sorachatgames.alert")) {
                    p.sendMessage(alert);
                }
            }
        }
    }

    private void broadcastToParticipants(final Component msg, final String soundName) {
        broadcastLinesToParticipants(List.of(msg), soundName);
    }

    private void broadcastLinesToParticipants(final List<Component> lines, final String soundName) {
        final PluginConfig cfg = this.plugin.pluginConfig();
        final Sound sound = (cfg.soundEnabled() && soundName != null) ? resolveSound(soundName) : null;

        for (final Player p : Bukkit.getOnlinePlayers()) {
            if (this.plugin.database().isOptedOut(p.getUniqueId())) {
                continue;
            }
            for (final Component line : lines) {
                p.sendMessage(line);
            }
            if (sound != null) {
                p.playSound(p.getLocation(), sound, cfg.soundVolume(), cfg.soundPitch());
            }
        }
    }

    private static Sound resolveSound(final String rawName) {
        if (rawName == null || rawName.isBlank()) return null;
        try {
            final String clean = rawName.trim().toLowerCase(Locale.ROOT);
            final NamespacedKey key = clean.contains(":")
                    ? NamespacedKey.fromString(clean)
                    : NamespacedKey.minecraft(clean);
            if (key == null) return null;
            return RegistryAccess.registryAccess().getRegistry(RegistryKey.SOUND_EVENT).get(key);
        } catch (final Exception ignored) {
            return null;
        }
    }

    private static String extractIp(final Player player) {
        if (player == null) return "";
        final InetSocketAddress addr = player.getAddress();
        if (addr == null || addr.getAddress() == null) return "";
        return addr.getAddress().getHostAddress();
    }
}
