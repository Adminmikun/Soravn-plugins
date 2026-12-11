package vn.soramc.chatgames.model;

import org.bukkit.scheduler.BukkitTask;
import vn.soramc.chatgames.config.PluginConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Phiên minigame đang hoạt động với khóa nội bộ chống race condition 100% giữa AsyncChatEvent và Main Thread.
 * Trả về SubmitResult nguyên tử ngay bên trong khối synchronized để không bao giờ trộn lẫn thứ hạng Top 1-2-3.
 */
public final class ActiveRound {

    private static final Set<String> MC_OPTIONS = Set.of("a", "b", "c", "d");

    public record WinnerEntry(
            int rank,
            UUID playerId,
            String playerName,
            String ip,
            String winningText,
            long elapsedMillis
    ) {
    }

    public record SubmitResult(
            SubmitOutcome outcome,
            WinnerEntry winner,
            int remainingSlots
    ) {
        public static SubmitResult of(final SubmitOutcome outcome) {
            return new SubmitResult(outcome, null, 0);
        }
    }

    public enum SubmitOutcome {
        WINNER_RECORDED,
        WINNER_COMPLETED,
        ALREADY_WON,
        IP_ALREADY_WON,
        WRONG_MC_LOCKED,
        WRONG_MC_RECORDED,
        WRONG_COOLDOWN,
        IGNORED,
        CLOSED
    }

    private final QuestionEntry question;
    private final PluginConfig.RewardTier rewardTier;
    private final double top1Money;
    private final long startedAtMillis;
    private final int timeoutSeconds;
    private final int maxWinners;
    private final boolean enforceUniqueIp;
    private final int mcMaxAttempts;
    private final long wrongCooldownMs;

    private boolean closed = false;
    private final List<WinnerEntry> winners = new ArrayList<>(3);
    private final Set<UUID> winnerIds = new HashSet<>();
    private final Set<String> winnerIps = new HashSet<>();

    private BukkitTask timeoutTask;
    private BukkitTask hintTask;
    private BukkitTask actionbarTask;
    private BukkitTask bonusWindowTask;

    private final Map<UUID, Integer> mcAttempts = new HashMap<>();
    private final Map<UUID, Long> wrongCooldowns = new HashMap<>();

    public ActiveRound(
            final QuestionEntry question,
            final PluginConfig.RewardTier rewardTier,
            final double top1Money,
            final int timeoutSeconds,
            final int maxWinners,
            final boolean enforceUniqueIp,
            final int mcMaxAttempts,
            final long wrongCooldownMs
    ) {
        this.question = question;
        this.rewardTier = rewardTier;
        this.top1Money = top1Money;
        this.startedAtMillis = System.currentTimeMillis();
        this.timeoutSeconds = timeoutSeconds;
        this.maxWinners = Math.max(1, maxWinners);
        this.enforceUniqueIp = enforceUniqueIp;
        this.mcMaxAttempts = Math.max(1, mcMaxAttempts);
        this.wrongCooldownMs = Math.max(0L, wrongCooldownMs);
    }

    public QuestionEntry question() {
        return this.question;
    }

    public PluginConfig.RewardTier rewardTier() {
        return this.rewardTier;
    }

    public double top1Money() {
        return this.top1Money;
    }

    public long startedAtMillis() {
        return this.startedAtMillis;
    }

    public int timeoutSeconds() {
        return this.timeoutSeconds;
    }

    public int maxWinners() {
        return this.maxWinners;
    }

    public synchronized boolean isClosed() {
        return this.closed;
    }

    public synchronized void attachTasks(
            final BukkitTask timeoutTask,
            final BukkitTask hintTask,
            final BukkitTask actionbarTask
    ) {
        this.timeoutTask = timeoutTask;
        this.hintTask = hintTask;
        this.actionbarTask = actionbarTask;
        if (this.closed) {
            cancelTasksLocked();
        }
    }

    public synchronized void attachBonusWindowTask(final BukkitTask task) {
        if (this.bonusWindowTask != null) {
            this.bonusWindowTask.cancel();
        }
        this.bonusWindowTask = task;
        if (this.closed && this.bonusWindowTask != null) {
            this.bonusWindowTask.cancel();
            this.bonusWindowTask = null;
        }
    }

    public synchronized void cancelTasks() {
        cancelTasksLocked();
    }

    private void cancelTasksLocked() {
        if (this.timeoutTask != null) {
            this.timeoutTask.cancel();
            this.timeoutTask = null;
        }
        if (this.hintTask != null) {
            this.hintTask.cancel();
            this.hintTask = null;
        }
        if (this.actionbarTask != null) {
            this.actionbarTask.cancel();
            this.actionbarTask = null;
        }
        if (this.bonusWindowTask != null) {
            this.bonusWindowTask.cancel();
            this.bonusWindowTask = null;
        }
    }

    public synchronized boolean close() {
        if (this.closed) {
            return false;
        }
        this.closed = true;
        cancelTasksLocked();
        return true;
    }

    public synchronized SubmitResult trySubmit(
            final UUID playerId,
            final String playerName,
            final String ip,
            final String rawMessage,
            final String normalizedStrict
    ) {
        if (this.closed) {
            return SubmitResult.of(SubmitOutcome.CLOSED);
        }

        final long now = System.currentTimeMillis();

        if (this.winnerIds.contains(playerId)) {
            return SubmitResult.of(this.question.matches(rawMessage) ? SubmitOutcome.ALREADY_WON : SubmitOutcome.IGNORED);
        }

        if (this.question.isMultipleChoice()) {
            if (!MC_OPTIONS.contains(normalizedStrict)) {
                return SubmitResult.of(SubmitOutcome.IGNORED);
            }
            final int used = this.mcAttempts.getOrDefault(playerId, 0);
            if (used >= this.mcMaxAttempts) {
                return SubmitResult.of(SubmitOutcome.WRONG_MC_LOCKED);
            }
            if (this.question.matches(rawMessage)) {
                return recordWinnerLocked(playerId, playerName, ip, rawMessage, now);
            }
            this.mcAttempts.put(playerId, used + 1);
            return SubmitResult.of(SubmitOutcome.WRONG_MC_RECORDED);
        }

        if (this.question.matches(rawMessage)) {
            final Long lastWrong = this.wrongCooldowns.get(playerId);
            if (lastWrong != null && (now - lastWrong) < this.wrongCooldownMs) {
                return SubmitResult.of(SubmitOutcome.WRONG_COOLDOWN);
            }
            return recordWinnerLocked(playerId, playerName, ip, rawMessage, now);
        }

        if (this.wrongCooldownMs > 0L && isShortGuessCandidate(normalizedStrict)) {
            this.wrongCooldowns.put(playerId, now);
        }
        return SubmitResult.of(SubmitOutcome.IGNORED);
    }

    private SubmitResult recordWinnerLocked(
            final UUID playerId,
            final String playerName,
            final String ip,
            final String rawMessage,
            final long now
    ) {
        final boolean trackableIp = isTrackableIp(ip);
        if (this.enforceUniqueIp && trackableIp && this.winnerIps.contains(ip)) {
            return SubmitResult.of(SubmitOutcome.IP_ALREADY_WON);
        }

        final int rank = this.winners.size() + 1;
        final long elapsed = Math.max(1L, now - this.startedAtMillis);
        final WinnerEntry entry = new WinnerEntry(
                rank, playerId, playerName, ip == null ? "" : ip, rawMessage.trim(), elapsed);
        this.winners.add(entry);
        this.winnerIds.add(playerId);
        if (trackableIp) {
            this.winnerIps.add(ip);
        }

        final int remaining = Math.max(0, this.maxWinners - this.winners.size());
        if (this.winners.size() >= this.maxWinners) {
            this.closed = true;
            return new SubmitResult(SubmitOutcome.WINNER_COMPLETED, entry, 0);
        }
        return new SubmitResult(SubmitOutcome.WINNER_RECORDED, entry, remaining);
    }

    private static boolean isTrackableIp(final String ip) {
        return ip != null && !ip.isEmpty()
                && !"127.0.0.1".equals(ip)
                && !"0:0:0:0:0:0:0:1".equals(ip)
                && !"::1".equals(ip);
    }

    private boolean isShortGuessCandidate(final String normalizedStrict) {
        final GameModeType mode = this.question.mode();
        if (mode != GameModeType.MATH && mode != GameModeType.UNSCRAMBLE && mode != GameModeType.REACTION) {
            return false;
        }
        return !normalizedStrict.isEmpty() && normalizedStrict.length() <= 16 && !normalizedStrict.contains("  ");
    }

    public synchronized List<WinnerEntry> winnersSnapshot() {
        return List.copyOf(this.winners);
    }
}
