package vn.soramc.chatgames.hook;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.event.server.ServiceUnregisterEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import vn.soramc.chatgames.SoraChatGamesPlugin;

import java.util.UUID;

/**
 * Lớp cô lập hoàn toàn import Vault API để tránh NoClassDefFoundError khi máy chủ không cài Vault,
 * đồng thời tự động cập nhật provider khi plugin Economy (EssentialsX, CMI...) đăng ký muộn.
 */
public final class VaultEconomyHook implements Listener {

    private final SoraChatGamesPlugin plugin;
    private volatile Economy economy;

    public VaultEconomyHook(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
        refresh();
    }

    public void refresh() {
        final RegisteredServiceProvider<Economy> rsp =
                this.plugin.getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp != null) {
            this.economy = rsp.getProvider();
        } else {
            this.economy = null;
        }
    }

    public boolean isReady() {
        return this.economy != null;
    }

    public String providerName() {
        final Economy econ = this.economy;
        return econ == null ? "none" : econ.getName();
    }

    public boolean deposit(final UUID uuid, final double amount) {
        final Economy econ = this.economy;
        if (econ == null || amount <= 0.0) {
            return false;
        }
        final OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(uuid);
        return econ.depositPlayer(offlinePlayer, amount).transactionSuccess();
    }

    @EventHandler
    public void onServiceRegister(final ServiceRegisterEvent event) {
        if (event.getProvider().getService() == Economy.class) {
            refresh();
            if (this.economy != null) {
                this.plugin.getLogger().info("Đã tự động cập nhật Vault Economy provider: " + this.economy.getName());
            }
        }
    }

    @EventHandler
    public void onServiceUnregister(final ServiceUnregisterEvent event) {
        if (event.getProvider().getService() == Economy.class) {
            refresh();
        }
    }
}
