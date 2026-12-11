package vn.soramc.soracheck;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.util.PEVersion;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import vn.soramc.soracheck.commands.SoraCheckCommand;
import vn.soramc.soracheck.modules.BrandChannelMonitor;
import vn.soramc.soracheck.modules.CombatBehaviorMonitor;
import vn.soramc.soracheck.modules.ForensicAuditor;
import vn.soramc.soracheck.modules.SignModProbe;
import vn.soramc.soracheck.modules.WatchlistManager;
import vn.soramc.soracheck.util.AlertManager;
import vn.soramc.soracheck.util.BedrockDetector;
import vn.soramc.soracheck.util.StrikeManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class SoraCheckPlugin extends JavaPlugin implements Listener {

    private static final PEVersion MIN_PE_FOR_26_2 = new PEVersion(2, 12, 1);
    private static final PEVersion MIN_PE_FOR_26_3 = new PEVersion(2, 15, 0);

    private BedrockDetector bedrockDetector;
    private AlertManager alertManager;
    private StrikeManager strikeManager;
    private WatchlistManager watchlistManager;
    private ForensicAuditor forensicAuditor;
    private BrandChannelMonitor brandChannelMonitor;
    private SignModProbe signModProbe;
    private CombatBehaviorMonitor combatBehaviorMonitor;

    private final List<PacketListenerCommon> registeredPacketListeners = new ArrayList<>();
    private final Set<UUID> bypassCache = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> rateLimitedErrorLogs = new ConcurrentHashMap<>();
    private BukkitTask permRefreshTask;

    private volatile boolean debugEnabled = false;
    private volatile String nLoginHookMode = "auto";
    private volatile boolean nLoginInstalled = false;
    private volatile Object nLoginApi;
    private volatile Method nLoginIsAuthenticated;
    private volatile Method nLoginIsAvailable;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reloadCoreSettings();

        if (PacketEvents.getAPI() == null || !PacketEvents.getAPI().isInitialized()) {
            getLogger().severe("PacketEvents is NOT initialized! SoraCheck V7 requires PacketEvents 2.12.1+ on Paper/Leaf 26.2.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        checkPacketEventsVersionCompatibility();
        initNLoginHook();

        this.bedrockDetector = new BedrockDetector();
        this.alertManager = new AlertManager(this);
        this.strikeManager = new StrikeManager(this, alertManager);
        this.watchlistManager = new WatchlistManager(this, bedrockDetector, alertManager, strikeManager);
        this.forensicAuditor = new ForensicAuditor(this, watchlistManager, alertManager);
        this.brandChannelMonitor = new BrandChannelMonitor(this, bedrockDetector, alertManager, strikeManager);
        this.signModProbe = new SignModProbe(this, bedrockDetector, alertManager, strikeManager, brandChannelMonitor);
        this.combatBehaviorMonitor = new CombatBehaviorMonitor(this, bedrockDetector, alertManager, watchlistManager);

        var pm = Bukkit.getPluginManager();
        pm.registerEvents(this, this);
        pm.registerEvents(signModProbe, this);
        pm.registerEvents(watchlistManager, this);
        pm.registerEvents(forensicAuditor, this);
        pm.registerEvents(combatBehaviorMonitor, this);

        var pem = PacketEvents.getAPI().getEventManager();
        registeredPacketListeners.add(pem.registerListener(signModProbe, PacketListenerPriority.LOWEST));
        registeredPacketListeners.add(pem.registerListener(brandChannelMonitor, PacketListenerPriority.LOW));
        registeredPacketListeners.add(pem.registerListener(watchlistManager, PacketListenerPriority.MONITOR));
        registeredPacketListeners.add(pem.registerListener(combatBehaviorMonitor, PacketListenerPriority.MONITOR));

        refreshPermissionCaches();
        permRefreshTask = Bukkit.getScheduler().runTaskTimer(this, this::refreshPermissionCaches, 100L, 100L);

        PluginCommand cmd = getCommand("soracheck");
        if (cmd != null) {
            SoraCheckCommand executor = new SoraCheckCommand(this);
            cmd.setExecutor(executor);
            cmd.setTabCompleter(executor);
        }

        getLogger().info("SoraCheck v" + getDescription().getVersion() + " enabled! "
                + "(MC: " + Bukkit.getMinecraftVersion()
                + ", PE: " + PacketEvents.getAPI().getVersion()
                + ", Floodgate: " + (bedrockDetector.isFloodgateAvailable() ? "StrictAPI" : "UUID-Fallback")
                + ", nLogin: " + getNLoginStatusSummary()
                + ", VulcanHook: " + (watchlistManager.isVulcanHooked() ? "MethodHandle" : "Standalone")
                + ", CombatMonitor: " + (combatBehaviorMonitor.isEnabled() ? "ON" : "OFF")
                + ", Debug: " + (debugEnabled ? "ON" : "OFF") + ")");
    }

    private void checkPacketEventsVersionCompatibility() {
        try {
            String mcVer = Bukkit.getMinecraftVersion();
            PEVersion peVer = PacketEvents.getAPI().getVersion();
            if (mcVer == null || peVer == null) return;
            if (mcVer.startsWith("26.3") && peVer.isOlderThan(MIN_PE_FOR_26_3)) {
                getLogger().severe("CRITICAL: MC " + mcVer + " requires PacketEvents 2.15.0+ (current: " + peVer + ").");
            } else if (mcVer.startsWith("26.2") && peVer.isOlderThan(MIN_PE_FOR_26_2)) {
                getLogger().warning("MC 26.2 requires PacketEvents 2.12.0+ (current: " + peVer + "). Please update PacketEvents!");
            }
        } catch (Throwable t) {
            logErrorRateLimited("pe_ver_check", "Failed checking PacketEvents version", t);
        }
    }

    @Override
    public void onDisable() {
        if (permRefreshTask != null) {
            permRefreshTask.cancel();
            permRefreshTask = null;
        }
        if (PacketEvents.getAPI() != null && PacketEvents.getAPI().isInitialized()) {
            for (PacketListenerCommon listener : registeredPacketListeners) {
                try {
                    PacketEvents.getAPI().getEventManager().unregisterListener(listener);
                } catch (Throwable ignored) {
                }
            }
        }
        registeredPacketListeners.clear();

        if (signModProbe != null) signModProbe.shutdown();
        if (brandChannelMonitor != null) brandChannelMonitor.shutdown();
        if (combatBehaviorMonitor != null) combatBehaviorMonitor.shutdown();
        if (forensicAuditor != null) forensicAuditor.shutdown();
        if (watchlistManager != null) watchlistManager.shutdown();
        if (strikeManager != null) strikeManager.shutdown();
        if (alertManager != null) alertManager.shutdown();
        bypassCache.clear();
        rateLimitedErrorLogs.clear();
    }

    private void reloadCoreSettings() {
        var cfg = getConfig();
        this.debugEnabled = cfg.getBoolean("general.debug", false);
        String mode = cfg.getString("auth.nlogin-hook-mode", "auto");
        if (mode == null) mode = "auto";
        mode = mode.trim().toLowerCase(Locale.ROOT);
        if (!mode.equals("auto") && !mode.equals("strict") && !mode.equals("disabled")) {
            mode = "auto";
        }
        this.nLoginHookMode = mode;
    }

    public boolean isDebugEnabled() {
        return debugEnabled;
    }

    public void setDebugEnabled(boolean enabled) {
        this.debugEnabled = enabled;
    }

    public void debug(String message) {
        if (debugEnabled) {
            getLogger().info("[DEBUG] " + message);
        }
    }

    public void logErrorRateLimited(String key, String message, Throwable t) {
        long now = System.currentTimeMillis();
        Long last = rateLimitedErrorLogs.get(key);
        if (last != null && (now - last) < 60_000L) return;
        rateLimitedErrorLogs.put(key, now);
        String detail = (t == null) ? "" : (" -> " + t.getClass().getSimpleName() + ": " + t.getMessage());
        getLogger().warning("[SoraCheck-Error:" + key + "] " + message + detail);
    }

    private void refreshPermissionCaches() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            updatePlayerCaches(p);
        }
    }

    private void updatePlayerCaches(Player p) {
        UUID uuid = p.getUniqueId();
        if (p.hasPermission("soracheck.bypass")) bypassCache.add(uuid); else bypassCache.remove(uuid);
    }

    public boolean hasBypassCached(UUID uuid) {
        return uuid != null && bypassCache.contains(uuid);
    }

    private void initNLoginHook() {
        if ("disabled".equals(nLoginHookMode)) {
            this.nLoginInstalled = false;
            this.nLoginApi = null;
            this.nLoginIsAuthenticated = null;
            this.nLoginIsAvailable = null;
            return;
        }
        Plugin nLoginPlugin = Bukkit.getPluginManager().getPlugin("nLogin");
        if (nLoginPlugin == null || !nLoginPlugin.isEnabled()) {
            this.nLoginInstalled = false;
            this.nLoginApi = null;
            this.nLoginIsAuthenticated = null;
            this.nLoginIsAvailable = null;
            return;
        }
        this.nLoginInstalled = true;
        try {
            Class<?> apiClass = Class.forName("com.nickuc.login.api.nLoginAPI");
            Method getApi = apiClass.getMethod("getApi");
            Object api = getApi.invoke(null);
            if (api != null) {
                Method isAuth = apiClass.getMethod("isAuthenticated", String.class);
                Method isAvail = null;
                try {
                    isAvail = apiClass.getMethod("isAvailable");
                } catch (NoSuchMethodException ignored) {
                }
                this.nLoginApi = api;
                this.nLoginIsAuthenticated = isAuth;
                this.nLoginIsAvailable = isAvail;
            }
        } catch (Throwable t) {
            logErrorRateLimited("nlogin_init", "nLogin detected but API hook failed (mode=" + nLoginHookMode + ")", t);
        }
    }

    public String getNLoginHookMode() {
        return nLoginHookMode;
    }

    public String getNLoginStatusSummary() {
        if ("disabled".equals(nLoginHookMode)) return "Disabled";
        if (!nLoginInstalled) return "NotInstalled(" + nLoginHookMode + ")";
        if (nLoginApi == null) return "ApiUnavailable(" + nLoginHookMode + ")";
        return "Hooked(" + nLoginHookMode + ")";
    }

    public boolean isPlayerAuthenticated(Player player) {
        if (player == null) return false;
        if ("disabled".equals(nLoginHookMode)) return true;

        Plugin nLoginPlugin = Bukkit.getPluginManager().getPlugin("nLogin");
        if (nLoginPlugin == null || !nLoginPlugin.isEnabled()) {
            return true;
        }
        if (nLoginApi == null || nLoginIsAuthenticated == null) {
            initNLoginHook();
            if (nLoginApi == null || nLoginIsAuthenticated == null) {
                return !"strict".equals(nLoginHookMode);
            }
        }
        try {
            if (nLoginIsAvailable != null) {
                Object avail = nLoginIsAvailable.invoke(nLoginApi);
                if (avail instanceof Boolean b && !b) {
                    return !"strict".equals(nLoginHookMode);
                }
            }
            Object res = nLoginIsAuthenticated.invoke(nLoginApi, player.getName());
            return res instanceof Boolean b && b;
        } catch (Throwable t) {
            logErrorRateLimited("nlogin_check", "nLogin isAuthenticated check failed (mode=" + nLoginHookMode + ")", t);
            return false;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        updatePlayerCaches(p);
        if (brandChannelMonitor != null) {
            brandChannelMonitor.onPlayerJoin(p);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player p = event.getPlayer();
        UUID uuid = p.getUniqueId();
        bypassCache.remove(uuid);
        if (signModProbe != null) signModProbe.onPlayerQuit(uuid);
        if (brandChannelMonitor != null) brandChannelMonitor.onPlayerQuit(uuid, p.getName());
        if (combatBehaviorMonitor != null) combatBehaviorMonitor.onPlayerQuit(uuid);
        if (forensicAuditor != null) forensicAuditor.onPlayerQuit(uuid);
        if (watchlistManager != null) watchlistManager.onPlayerQuit(uuid);
        if (alertManager != null) alertManager.onPlayerQuit(uuid);
    }

    public void reloadPluginConfig() {
        reloadConfig();
        reloadCoreSettings();
        initNLoginHook();
        refreshPermissionCaches();
        if (alertManager != null) alertManager.reload();
        if (strikeManager != null) strikeManager.reload();
        if (watchlistManager != null) watchlistManager.reload();
        if (forensicAuditor != null) forensicAuditor.reload();
        if (brandChannelMonitor != null) brandChannelMonitor.reload();
        if (signModProbe != null) signModProbe.reload();
        if (combatBehaviorMonitor != null) combatBehaviorMonitor.reload();
    }

    public BedrockDetector getBedrockDetector() { return bedrockDetector; }
    public AlertManager getAlertManager() { return alertManager; }
    public StrikeManager getStrikeManager() { return strikeManager; }
    public WatchlistManager getWatchlistManager() { return watchlistManager; }
    public ForensicAuditor getForensicAuditor() { return forensicAuditor; }
    public SignModProbe getSignModProbe() { return signModProbe; }
    public BrandChannelMonitor getBrandChannelMonitor() { return brandChannelMonitor; }
    public CombatBehaviorMonitor getCombatBehaviorMonitor() { return combatBehaviorMonitor; }
}
