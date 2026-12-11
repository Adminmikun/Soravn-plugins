package vn.soramc.soracheck.util;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Hardened Bedrock (Geyser/Floodgate) detector (V5).
 * - When Floodgate API is available, trusts ONLY FloodgateApi.isFloodgatePlayer(uuid).
 * - Safe against load-order races: does NOT lock initAttempted=true if Floodgate plugin
 *   has not finished enabling yet.
 * - Exposes dynamic Floodgate prefix and sync-error detection (UUID MSB == 0 when API returns false)
 *   to prevent mass false-positives if Velocity <-> Backend key.pem ever desyncs.
 */
public final class BedrockDetector {

    private volatile Object floodgateApiInstance;
    private volatile Method isFloodgatePlayerMethod;
    private volatile Method getPlayerMethod;
    private volatile Method getPlayerPrefixMethod;
    private volatile Method getDeviceOsMethod;
    private volatile Method getVersionMethod;
    private volatile boolean initFailedPermanently;
    private volatile long lastInitAttemptMs = 0L;

    public BedrockDetector() {
        tryInitFloodgate();
    }

    private void tryInitFloodgate() {
        if (floodgateApiInstance != null || initFailedPermanently) return;
        long now = System.currentTimeMillis();
        if (lastInitAttemptMs > 0L && (now - lastInitAttemptMs) < 30_000L) return;
        lastInitAttemptMs = now;
        try {
            var fgPlugin = Bukkit.getPluginManager().getPlugin("floodgate");
            if (fgPlugin == null || !fgPlugin.isEnabled()) {
                // Do not lock initFailedPermanently: Floodgate may still be enabling
                return;
            }
            Class<?> apiClass = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            Method getInstance = apiClass.getMethod("getInstance");
            Object api = getInstance.invoke(null);
            if (api == null) return;

            Method isFg = apiClass.getMethod("isFloodgatePlayer", UUID.class);
            Method getPl = apiClass.getMethod("getPlayer", UUID.class);
            Method getPref = null;
            try {
                getPref = apiClass.getMethod("getPlayerPrefix");
            } catch (NoSuchMethodException ignored) {
            }
            Class<?> fgPlayerIface = Class.forName("org.geysermc.floodgate.api.player.FloodgatePlayer");
            Method devOs = fgPlayerIface.getMethod("getDeviceOs");
            Method ver = fgPlayerIface.getMethod("getVersion");

            this.isFloodgatePlayerMethod = isFg;
            this.getPlayerMethod = getPl;
            this.getPlayerPrefixMethod = getPref;
            this.getDeviceOsMethod = devOs;
            this.getVersionMethod = ver;
            this.floodgateApiInstance = api;
        } catch (ClassNotFoundException | NoSuchMethodException incompatible) {
            initFailedPermanently = true;
        } catch (Throwable ignored) {
        }
    }

    public boolean isFloodgateAvailable() {
        if (floodgateApiInstance == null && !initFailedPermanently) {
            tryInitFloodgate();
        }
        return floodgateApiInstance != null;
    }

    public String getFloodgatePrefix() {
        Object api = this.floodgateApiInstance;
        Method pref = this.getPlayerPrefixMethod;
        if (api != null && pref != null) {
            try {
                Object res = pref.invoke(api);
                if (res instanceof String s && !s.isEmpty()) return s;
            } catch (Throwable ignored) {
            }
        }
        return ".";
    }

    public boolean isBedrock(Player player) {
        if (player == null || player.hasMetadata("NPC")) return false;
        return isBedrock(player.getUniqueId());
    }

    public boolean isBedrock(UUID uuid) {
        if (uuid == null) return false;
        if (floodgateApiInstance == null && !initFailedPermanently) {
            tryInitFloodgate();
        }
        Object api = this.floodgateApiInstance;
        Method isFg = this.isFloodgatePlayerMethod;
        if (api != null && isFg != null) {
            try {
                Object result = isFg.invoke(api, uuid);
                return result instanceof Boolean b && b;
            } catch (Throwable ignored) {
                return false;
            }
        }
        // Only used when Floodgate plugin is NOT installed on backend
        return uuid.getMostSignificantBits() == 0L;
    }

    /**
     * Detects possible Floodgate Velocity <-> Backend desync (e.g., key.pem mismatch or dropped packet):
     * UUID has Floodgate XUID structure (MSB == 0) while FloodgateApi says false.
     */
    public boolean isPossibleFloodgateSyncError(UUID uuid) {
        if (uuid == null) return false;
        return isFloodgateAvailable() && !isBedrock(uuid) && uuid.getMostSignificantBits() == 0L;
    }

    public String getBedrockDeviceInfo(UUID uuid) {
        if (uuid == null || !isBedrock(uuid)) return "Java";
        Object api = this.floodgateApiInstance;
        Method getPl = this.getPlayerMethod;
        if (api != null && getPl != null) {
            try {
                Object fgPlayer = getPl.invoke(api, uuid);
                if (fgPlayer != null) {
                    Object os = getDeviceOsMethod != null ? getDeviceOsMethod.invoke(fgPlayer) : null;
                    Object version = getVersionMethod != null ? getVersionMethod.invoke(fgPlayer) : null;
                    return "Bedrock (" + (os != null ? os.toString() : "Unknown")
                            + (version != null ? " " + version : "") + ")";
                }
            } catch (Throwable ignored) {
            }
        }
        return "Bedrock (Geyser)";
    }
}
