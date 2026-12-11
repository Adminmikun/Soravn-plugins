package vn.soramc.chatgames.listener;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import vn.soramc.chatgames.SoraChatGamesPlugin;
import vn.soramc.chatgames.model.ActiveRound;
import vn.soramc.chatgames.util.TextNormalizer;

import java.net.InetSocketAddress;
import java.util.UUID;

/**
 * Lắng nghe chat trực tiếp ở EventPriority.HIGHEST:
 * - Chat trò chuyện bình thường KHÔNG bao giờ bị nuốt.
 * - Dùng SubmitResult nguyên tử từ ActiveRound để không bao giờ xảy ra race condition khi 2 người trả lời đúng sát nhau.
 */
public final class ChatGameListener implements Listener {

    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();
    private final SoraChatGamesPlugin plugin;

    public ChatGameListener(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAsyncChat(final AsyncChatEvent event) {
        final Player player = event.getPlayer();
        final UUID uuid = player.getUniqueId();

        this.plugin.gameManager().markActive(uuid);

        final ActiveRound round = this.plugin.gameManager().activeRound();
        if (round == null || round.isClosed()) {
            return;
        }
        if (!player.hasPermission("sorachatgames.play")) {
            return;
        }
        if (this.plugin.database().isOptedOut(uuid)) {
            return;
        }

        final int onlineCount = Bukkit.getOnlinePlayers().size();
        if (onlineCount >= 4 && event.viewers().size() < Math.max(2, onlineCount / 2)) {
            return;
        }

        final String rawText = PLAIN.serialize(event.originalMessage());
        final String strictNormalized = TextNormalizer.normalizeStrict(rawText);
        if (strictNormalized.isEmpty()) {
            return;
        }

        final String ip = extractIp(player);
        final ActiveRound.SubmitResult result = round.trySubmit(uuid, player.getName(), ip, rawText, strictNormalized);
        switch (result.outcome()) {
            case WINNER_RECORDED -> {
                event.setCancelled(true);
                if (result.winner() != null) {
                    this.plugin.gameManager().onPartialWinnerAsync(round, result.winner(), result.remainingSlots());
                }
            }
            case WINNER_COMPLETED -> {
                if (round.maxWinners() > 1) {
                    event.setCancelled(true);
                }
                this.plugin.gameManager().onRoundCompletedAsync(round);
            }
            case IP_ALREADY_WON -> {
                event.setCancelled(true);
                player.sendMessage(this.plugin.messages().get("round-ip-limit", true));
            }
            case ALREADY_WON -> {
                event.setCancelled(true);
                player.sendMessage(this.plugin.messages().get("round-already-won", true));
            }
            case WRONG_MC_LOCKED -> player.sendMessage(this.plugin.messages().get("mc-already-tried", true));
            case WRONG_COOLDOWN -> player.sendMessage(this.plugin.messages().get("wrong-cooldown", true));
            default -> { /* IGNORED / WRONG_MC_RECORDED / CLOSED */ }
        }
    }

    private static String extractIp(final Player player) {
        final InetSocketAddress addr = player.getAddress();
        if (addr == null || addr.getAddress() == null) {
            return "";
        }
        return addr.getAddress().getHostAddress();
    }
}
