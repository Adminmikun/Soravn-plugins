package vn.soramc.chatgames.listener;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import vn.soramc.chatgames.SoraChatGamesPlugin;

/**
 * Theo dõi hoạt động thực (chống AFK ảo/clone đứng im) và quản lý vòng đời RAM cache online-only.
 */
public final class PlayerActivityListener implements Listener {

    private final SoraChatGamesPlugin plugin;

    public PlayerActivityListener(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(final PlayerJoinEvent event) {
        final Player p = event.getPlayer();
        this.plugin.database().loadPlayerAsync(p.getUniqueId(), p.getName());
        // Không gọi markActive ngay lúc vừa join để tránh tính người chưa qua nLogin ở lobby/sảnh
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(final PlayerQuitEvent event) {
        final var uuid = event.getPlayer().getUniqueId();
        this.plugin.gameManager().clearActivity(uuid);
        this.plugin.database().evictPlayer(uuid);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(final PlayerMoveEvent event) {
        if (event.hasChangedBlock()) {
            this.plugin.gameManager().markActive(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(final PlayerInteractEvent event) {
        this.plugin.gameManager().markActive(event.getPlayer().getUniqueId());
    }
}
