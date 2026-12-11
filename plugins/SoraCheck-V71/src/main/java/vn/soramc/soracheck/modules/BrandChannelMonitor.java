package vn.soramc.soracheck.modules;

import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.UserDisconnectEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.KnownPack;
import com.github.retrooper.packetevents.wrapper.configuration.client.WrapperConfigClientPluginMessage;
import com.github.retrooper.packetevents.wrapper.configuration.client.WrapperConfigClientSelectKnownPacks;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPluginMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import vn.soramc.soracheck.SoraCheckPlugin;
import vn.soramc.soracheck.util.AlertManager;
import vn.soramc.soracheck.util.BedrockDetector;
import vn.soramc.soracheck.util.StrikeManager;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Brand, Plugin Channel, KnownPacks & Anti-FakeBedrock Monitor (V7).
 * - Anti-64-Channel Flood: always checks blocked channels & canary prefixes BEFORE the 64-channel cap,
 *   and flags Protocol:ChannelFlood (+25) if a client floods > 64 channels.
 * - Anti-MidSession-BrandChange: uses putIfAbsent; if a client changes brand mid-session -> alert + Spoof:BrandChange (+45).
 * - KnownPacks scans against BOTH blockedBrands AND blockedChannels (stripping trailing ':').
 * - Velocity Offline-Mode Resilient + Paper API Fallback.
 */
public final class BrandChannelMonitor implements PacketListener {

    private static final int MAX_TRACKED_CHANNELS = 64;
    private static final int MAX_CHANNEL_NAME_LEN = 64;
    private static final long CIRCUIT_WINDOW_MS = 60_000L;
    private static final long CIRCUIT_PAUSE_MS = 15L * 60_000L;
    private static final long HEALTHY_BEDROCK_WINDOW_MS = 5L * 60_000L;
    private static final int CIRCUIT_MIN_SUBNETS = 5;
    private static final Pattern VALID_CHANNEL_PATTERN = Pattern.compile("^[a-z0-9_.-]+:[a-z0-9_./-]+$");

    private final SoraCheckPlugin plugin;
    private final BedrockDetector bedrockDetector;
    private final AlertManager alertManager;
    private final StrikeManager strikeManager;

    private volatile boolean enabled = true;
    private volatile boolean strikeOnBrand = true;
    private volatile boolean strikeOnChannel = true;
    private volatile int maxBrandLength = 64;
    private volatile boolean detectVanillaSpoof = true;
    private volatile boolean blockFakeBedrockPrefix = true;
    private volatile boolean strikeOnFakeGeyserBrand = false;
    private volatile boolean circuitBreakerEnabled = false;

    private volatile Set<String> blockedBrands = Collections.emptySet();
    private volatile Set<String> blockedChannels = Collections.emptySet();
    private volatile Set<String> allowedVanillaPrefixes = Collections.emptySet();
    private volatile Set<String> canaryPrefixes = Collections.emptySet();

    private final Set<UUID> activeConnections = ConcurrentHashMap.newKeySet();
    private final Set<String> activeUsernames = ConcurrentHashMap.newKeySet();
    private final Map<UUID, String> playerBrands = new ConcurrentHashMap<>();
    private final Map<UUID, Set<String>> playerChannels = new ConcurrentHashMap<>();
    private final Map<UUID, Set<String>> nonVanillaKnownPacks = new ConcurrentHashMap<>();
    private final Set<UUID> flaggedVanillaSpoof = ConcurrentHashMap.newKeySet();
    private final Set<UUID> flaggedFakeClient = ConcurrentHashMap.newKeySet();
    private final Set<UUID> flaggedInvalidRegister = ConcurrentHashMap.newKeySet();
    private final Set<UUID> flaggedChannelFlood = ConcurrentHashMap.newKeySet();
    private final Set<UUID> flaggedBrandChange = ConcurrentHashMap.newKeySet();
    private final Map<UUID, PendingViolation> pendingViolations = new ConcurrentHashMap<>();

    private final Map<String, String> brandsByName = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> channelsByName = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> knownPacksByName = new ConcurrentHashMap<>();
    private final Map<String, PendingViolation> pendingViolationsByName = new ConcurrentHashMap<>();

    private final Map<String, Long> recentSyncErrorSubnets = new ConcurrentHashMap<>();
    private volatile long lastHealthyBedrockJoinMs = 0L;
    private volatile long fakeBedrockPausedUntilMs = 0L;

    public BrandChannelMonitor(SoraCheckPlugin plugin, BedrockDetector bedrockDetector,
                               AlertManager alertManager, StrikeManager strikeManager) {
        this.plugin = plugin;
        this.bedrockDetector = bedrockDetector;
        this.alertManager = alertManager;
        this.strikeManager = strikeManager;
        reload();
    }

    public void reload() {
        var cfg = plugin.getConfig();
        this.enabled = cfg.getBoolean("brand-monitor.enabled", true);
        this.strikeOnBrand = cfg.getBoolean("brand-monitor.apply-strike-on-brand", true);
        this.strikeOnChannel = cfg.getBoolean("brand-monitor.apply-strike-on-channel", true);
        this.maxBrandLength = cfg.getInt("brand-monitor.max-brand-length", 64);
        this.detectVanillaSpoof = cfg.getBoolean("brand-monitor.detect-vanilla-spoof", true);
        this.blockFakeBedrockPrefix = cfg.getBoolean("brand-monitor.anti-fake-bedrock.block-java-prefix", true);
        this.strikeOnFakeGeyserBrand = cfg.getBoolean("brand-monitor.anti-fake-bedrock.strike-on-fake-geyser-brand", false);
        this.circuitBreakerEnabled = cfg.getBoolean("brand-monitor.anti-fake-bedrock.circuit-breaker-enabled", false);

        Set<String> brands = new HashSet<>();
        for (String s : cfg.getStringList("brand-monitor.blocked-brands")) {
            if (s != null && !s.isBlank()) brands.add(s.toLowerCase(Locale.ROOT).trim());
        }
        this.blockedBrands = brands;

        Set<String> channels = new HashSet<>();
        for (String s : cfg.getStringList("brand-monitor.blocked-channels")) {
            if (s != null && !s.isBlank()) channels.add(s.toLowerCase(Locale.ROOT).trim());
        }
        this.blockedChannels = channels;

        Set<String> vanilla = new HashSet<>();
        for (String s : cfg.getStringList("brand-monitor.allowed-vanilla-channels")) {
            if (s != null && !s.isBlank()) vanilla.add(s.toLowerCase(Locale.ROOT).trim());
        }
        this.allowedVanillaPrefixes = vanilla;

        Set<String> canaries = new HashSet<>();
        var canSec = cfg.getConfigurationSection("mod-probe.channel-canaries");
        if (canSec != null) {
            for (String k : canSec.getKeys(false)) {
                if (k != null && !k.isBlank()) canaries.add(k.toLowerCase(Locale.ROOT).trim());
            }
        }
        this.canaryPrefixes = canaries;
    }

    private UUID resolvePacketUuid(PacketReceiveEvent event) {
        Object rawPlayer = event.getPlayer();
        if (rawPlayer instanceof Player bp) {
            return bp.getUniqueId();
        }
        User user = event.getUser();
        return user != null ? user.getUUID() : null;
    }

    private String resolvePacketUsername(PacketReceiveEvent event) {
        Object rawPlayer = event.getPlayer();
        if (rawPlayer instanceof Player bp) {
            return bp.getName().toLowerCase(Locale.ROOT);
        }
        User user = event.getUser();
        if (user != null && user.getName() != null && !user.getName().isBlank()) {
            return user.getName().toLowerCase(Locale.ROOT);
        }
        return null;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!enabled) return;

        if (event.getPacketType() == PacketType.Configuration.Client.SELECT_KNOWN_PACKS) {
            UUID uuid = resolvePacketUuid(event);
            String uname = resolvePacketUsername(event);
            if (uuid == null && uname == null) return;
            if (uuid != null && bedrockDetector.isBedrock(uuid)) return;
            if (uuid != null) activeConnections.add(uuid);
            if (uname != null) activeUsernames.add(uname);
            try {
                WrapperConfigClientSelectKnownPacks wrapper = new WrapperConfigClientSelectKnownPacks(event);
                List<KnownPack> packs = wrapper.getKnownPacks();
                if (packs != null) {
                    Set<String> nonVanilla = (uuid != null)
                            ? nonVanillaKnownPacks.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet())
                            : null;
                    Set<String> nonVanillaByName = (uname != null)
                            ? knownPacksByName.computeIfAbsent(uname, k -> ConcurrentHashMap.newKeySet())
                            : null;
                    for (KnownPack kp : packs) {
                        if (kp == null) continue;
                        String ns = kp.getNamespace();
                        if (ns != null && !ns.equalsIgnoreCase("minecraft")) {
                            String lowerNs = ns.toLowerCase(Locale.ROOT);
                            if (nonVanilla != null && nonVanilla.size() < 32) nonVanilla.add(lowerNs);
                            if (nonVanillaByName != null && nonVanillaByName.size() < 32) nonVanillaByName.add(lowerNs);
                        }
                    }
                }
            } catch (Throwable t) {
                plugin.logErrorRateLimited("known_packs", "Failed decoding SELECT_KNOWN_PACKS", t);
            }
            return;
        }

        String channelName;
        byte[] data;
        try {
            if (event.getPacketType() == PacketType.Play.Client.PLUGIN_MESSAGE) {
                WrapperPlayClientPluginMessage pm = new WrapperPlayClientPluginMessage(event);
                channelName = pm.getChannelName();
                data = pm.getData();
            } else if (event.getPacketType() == PacketType.Configuration.Client.PLUGIN_MESSAGE) {
                WrapperConfigClientPluginMessage pm = new WrapperConfigClientPluginMessage(event);
                channelName = pm.getChannelName();
                data = pm.getData();
            } else {
                return;
            }
        } catch (Throwable t) {
            plugin.logErrorRateLimited("plugin_msg_decode", "Failed decoding PLUGIN_MESSAGE", t);
            return;
        }

        if (channelName == null || data == null) return;
        UUID uuid = resolvePacketUuid(event);
        String uname = resolvePacketUsername(event);
        if (uuid == null && uname == null) return;
        if (uuid != null && bedrockDetector.isBedrock(uuid)) return;
        if (uuid != null) activeConnections.add(uuid);
        if (uname != null) activeUsernames.add(uname);

        String lowerChannel = channelName.toLowerCase(Locale.ROOT);

        if (lowerChannel.equals("minecraft:brand") || lowerChannel.equals("mc|brand")) {
            String brand = decodeBrandVarInt(data);
            plugin.debug("[BrandMonitor] RECV brand='" + brand + "' user=" + (uname != null ? uname : uuid));
            if (brand.length() > maxBrandLength) {
                triggerViolation(uuid, uname, "Custom/Spoofed Client",
                        "Client Brand qua dai (" + brand.length() + " ky tu)", strikeOnBrand);
                return;
            }

            // V7 Anti-MidSession-BrandChange: keep first brand; alert & watchlist if changed mid-session
            if (uuid != null) {
                String existing = playerBrands.putIfAbsent(uuid, brand);
                if (existing != null && !existing.equalsIgnoreCase(brand) && flaggedBrandChange.add(uuid)) {
                    UUID targetUuid = uuid;
                    String oldBrand = existing;
                    String newBrand = brand;
                    if (plugin.isEnabled()) {
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            Player pl = Bukkit.getPlayer(targetUuid);
                            if (pl != null && pl.isOnline() && !pl.hasPermission("soracheck.bypass")) {
                                alertManager.alert(pl.getName(), "BrandChange",
                                        "Client doi Brand giua phien: &e" + oldBrand + " &7-> &c" + newBrand, false);
                                enrollWatchlist(pl, "Spoof:BrandChange", 45);
                            }
                        });
                    }
                }
            }
            if (uname != null) brandsByName.putIfAbsent(uname, brand);

            evaluateBrand(uuid, uname, brand);
            if (uuid != null) {
                Set<String> existingChannels = playerChannels.get(uuid);
                if (existingChannels != null && !existingChannels.isEmpty()) {
                    checkVanillaSpoof(uuid, existingChannels);
                }
            }
            return;
        }

        if (lowerChannel.equals("minecraft:register") || lowerChannel.equals("register")) {
            String raw = new String(data, StandardCharsets.UTF_8);
            String[] parts = raw.split("\0");
            Set<String> registered = (uuid != null) ? playerChannels.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet()) : null;
            Set<String> registeredByName = (uname != null) ? channelsByName.computeIfAbsent(uname, k -> ConcurrentHashMap.newKeySet()) : null;
            for (String p : parts) {
                String ch = p.trim().toLowerCase(Locale.ROOT);
                if (ch.isEmpty()) continue;
                if (ch.length() > MAX_CHANNEL_NAME_LEN) ch = ch.substring(0, MAX_CHANNEL_NAME_LEN);
                if (uuid != null && !VALID_CHANNEL_PATTERN.matcher(ch).matches() && !ch.startsWith("mc|") && flaggedInvalidRegister.add(uuid)) {
                    if (plugin.isEnabled()) {
                        String badCh = ch;
                        UUID targetUuid = uuid;
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            Player pl = Bukkit.getPlayer(targetUuid);
                            if (pl != null && pl.isOnline() && !pl.hasPermission("soracheck.bypass")) {
                                alertManager.alert(pl.getName(), "InvalidRegister",
                                        "Client gui kenh register sai chuan namespace:path -> &e" + badCh);
                                enrollWatchlist(pl, "Protocol:InvalidRegister", 25);
                            }
                        });
                    }
                }

                // Always evaluate blocked channel BEFORE the 64-channel cap!
                if (isBlockedChannel(ch)) {
                    triggerViolation(uuid, uname, friendlyModName(ch, ch), "Blocked Plugin Channel: " + ch, strikeOnChannel);
                    return;
                }

                boolean isCanary = isCanaryChannel(ch);
                if (registered != null) {
                    if (registered.size() < MAX_TRACKED_CHANNELS || isCanary) {
                        registered.add(ch);
                    } else if (uuid != null && flaggedChannelFlood.add(uuid) && plugin.isEnabled()) {
                        UUID targetUuid = uuid;
                        Bukkit.getScheduler().runTask(plugin, () -> {
                            Player pl = Bukkit.getPlayer(targetUuid);
                            if (pl != null && pl.isOnline() && !pl.hasPermission("soracheck.bypass")) {
                                alertManager.alert(pl.getName(), "ChannelFlood",
                                        "Client dang ky >" + MAX_TRACKED_CHANNELS + " plugin channels (nghi van flood che kenh canary)");
                                enrollWatchlist(pl, "Protocol:ChannelFlood", 25);
                            }
                        });
                    }
                }
                if (registeredByName != null && (registeredByName.size() < MAX_TRACKED_CHANNELS || isCanary)) {
                    registeredByName.add(ch);
                }

                if (uuid != null) checkSingleChannelVanillaSpoof(uuid, ch);
            }
            return;
        }

        if (isBlockedChannel(lowerChannel)) {
            event.setCancelled(true);
            triggerViolation(uuid, uname, friendlyModName(lowerChannel, lowerChannel),
                    "Blocked Channel Payload: " + lowerChannel, strikeOnChannel);
        }
    }

    private boolean isCanaryChannel(String ch) {
        for (String prefix : canaryPrefixes) {
            if (ch.startsWith(prefix)) return true;
        }
        return false;
    }

    private void evaluateBrand(UUID uuid, String uname, String brand) {
        if (brand == null || brand.isEmpty()) return;
        String lowerBrand = brand.toLowerCase(Locale.ROOT);
        for (String blocked : blockedBrands) {
            if (matchesBrandToken(lowerBrand, blocked)) {
                triggerViolation(uuid, uname, friendlyModName(blocked, brand), "Blocked Client Brand: " + brand, strikeOnBrand);
                return;
            }
        }
    }

    public static boolean matchesBrandToken(String lowerBrand, String blocked) {
        if (lowerBrand.equals(blocked)) return true;
        String[] tokens = lowerBrand.split("[^a-z0-9]+");
        for (String tok : tokens) {
            if (tok.equals(blocked)) return true;
            if (blocked.length() >= 6 && tok.contains(blocked)) return true;
            if (blocked.length() >= 4 && tok.startsWith(blocked)) return true;
        }
        return false;
    }

    private boolean isBlockedChannel(String lowerChannel) {
        for (String blocked : blockedChannels) {
            if (blocked.endsWith(":")) {
                if (lowerChannel.startsWith(blocked)) return true;
            } else if (lowerChannel.equals(blocked)) {
                return true;
            }
        }
        return false;
    }

    private boolean isBlockedKnownPackNamespace(String ns) {
        for (String blocked : blockedBrands) {
            if (matchesBrandToken(ns, blocked)) return true;
        }
        for (String ch : blockedChannels) {
            String clean = ch.endsWith(":") ? ch.substring(0, ch.length() - 1) : ch;
            int colon = clean.indexOf(':');
            if (colon > 0) clean = clean.substring(0, colon);
            if (!clean.isEmpty() && matchesBrandToken(ns, clean)) return true;
        }
        return false;
    }

    private String friendlyModName(String token, String fallback) {
        String t = token.toLowerCase(Locale.ROOT);
        if (t.startsWith("wdl:") || t.startsWith("worlddownloader") || t.startsWith("world_downloader")) return "WorldDownloader";
        if (t.startsWith("baritone")) return "Baritone";
        if (t.startsWith("seedcracker")) return "SeedCrackerX";
        if (t.startsWith("meteor")) return "Meteor Client";
        if (t.startsWith("thunderhack")) return "ThunderHack";
        if (t.startsWith("wurst")) return "Wurst Client";
        if (t.startsWith("liquidbounce")) return "LiquidBounce";
        if (t.startsWith("xray")) return "XRay Mod";
        if (t.startsWith("chestesp")) return "ChestESP";
        if (t.startsWith("marlowcrystal")) return "Marlow Crystal Optimizer";
        if (t.startsWith("rusherhack")) return "RusherHack";
        if (t.startsWith("aristois")) return "Aristois";
        if (t.startsWith("bleachhack")) return "BleachHack";
        if (t.startsWith("sigma")) return "Sigma Client";
        if (t.startsWith("vape")) return "Vape Client";
        if (t.startsWith("doomsday")) return "Doomsday Client";
        return fallback;
    }

    private void checkSingleChannelVanillaSpoof(UUID uuid, String ch) {
        if (!detectVanillaSpoof) return;
        String brand = playerBrands.get(uuid);
        if (brand == null || !brand.equalsIgnoreCase("vanilla")) return;
        for (String prefix : allowedVanillaPrefixes) {
            if (ch.startsWith(prefix)) return;
        }
        if (!plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p == null || !p.isOnline() || p.hasPermission("soracheck.bypass")) return;
            if (flaggedVanillaSpoof.add(uuid)) {
                alertManager.alert(p.getName(), "BrandSpoof",
                        "Khai 'vanilla' nhung dang ky kenh mod: &e" + ch);
                enrollWatchlist(p, "Spoof:VanillaChannel", 30);
            }
        });
    }

    private void checkVanillaSpoof(UUID uuid, Set<String> registered) {
        if (!detectVanillaSpoof) return;
        String brand = playerBrands.get(uuid);
        if (brand == null || !brand.equalsIgnoreCase("vanilla")) return;
        for (String ch : registered) {
            boolean allowed = false;
            for (String prefix : allowedVanillaPrefixes) {
                if (ch.startsWith(prefix)) {
                    allowed = true;
                    break;
                }
            }
            if (!allowed) {
                checkSingleChannelVanillaSpoof(uuid, ch);
                return;
            }
        }
    }

    private void triggerViolation(UUID uuid, String uname, String modName, String reason, boolean doStrike) {
        if (!plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = (uuid != null) ? Bukkit.getPlayer(uuid) : null;
            if (player == null && uname != null) {
                player = Bukkit.getPlayerExact(uname);
            }
            if (player == null || !player.isOnline()) {
                PendingViolation pv = new PendingViolation(modName, reason, doStrike);
                if (uuid != null && activeConnections.contains(uuid)) {
                    pendingViolations.putIfAbsent(uuid, pv);
                }
                if (uname != null && activeUsernames.contains(uname)) {
                    pendingViolationsByName.putIfAbsent(uname, pv);
                }
                return;
            }
            executeViolation(player, modName, reason, doStrike);
        });
    }

    public void onPlayerJoin(Player player) {
        if (!enabled) return;
        UUID uuid = player.getUniqueId();
        String uname = player.getName().toLowerCase(Locale.ROOT);
        activeConnections.add(uuid);
        activeUsernames.add(uname);

        String nameBrand = brandsByName.remove(uname);
        if (nameBrand != null) {
            playerBrands.putIfAbsent(uuid, nameBrand);
        }
        Set<String> nameChannels = channelsByName.remove(uname);
        if (nameChannels != null && !nameChannels.isEmpty()) {
            playerChannels.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet()).addAll(nameChannels);
        }
        Set<String> namePacks = knownPacksByName.remove(uname);
        if (namePacks != null && !namePacks.isEmpty()) {
            nonVanillaKnownPacks.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet()).addAll(namePacks);
        }

        if (!playerBrands.containsKey(uuid)) {
            String paperBrand = player.getClientBrandName();
            if (paperBrand != null && !paperBrand.isBlank()) {
                playerBrands.putIfAbsent(uuid, paperBrand.trim());
                plugin.debug("[BrandMonitor] Paper API fallback brand='" + paperBrand + "' for " + player.getName());
            }
        }
        Set<String> paperChannels = player.getListeningPluginChannels();
        if (paperChannels != null && !paperChannels.isEmpty()) {
            Set<String> tracked = playerChannels.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet());
            for (String ch : paperChannels) {
                if (ch != null && !ch.isBlank()) {
                    String lower = ch.toLowerCase(Locale.ROOT);
                    if (tracked.size() < MAX_TRACKED_CHANNELS || isCanaryChannel(lower) || isBlockedChannel(lower)) {
                        tracked.add(lower);
                    }
                }
            }
        }

        PendingViolation pending = pendingViolations.remove(uuid);
        PendingViolation pendingByName = pendingViolationsByName.remove(uname);
        if (pending == null) pending = pendingByName;
        if (pending != null) {
            executeViolation(player, pending.modName, pending.reason, pending.doStrike);
            if (pending.doStrike) return;
        }
        if (player.hasPermission("soracheck.bypass")) return;

        if (bedrockDetector.isBedrock(player)) {
            lastHealthyBedrockJoinMs = System.currentTimeMillis();
            return;
        }

        String resolvedBrand = playerBrands.get(uuid);
        if (resolvedBrand != null) {
            String lb = resolvedBrand.toLowerCase(Locale.ROOT);
            for (String blocked : blockedBrands) {
                if (matchesBrandToken(lb, blocked)) {
                    executeViolation(player, friendlyModName(blocked, resolvedBrand),
                            "Blocked Client Brand: " + resolvedBrand, strikeOnBrand);
                    if (strikeOnBrand) return;
                    break;
                }
            }
        }
        Set<String> existingChannels = playerChannels.get(uuid);
        if (existingChannels != null && !existingChannels.isEmpty()) {
            for (String ch : existingChannels) {
                if (isBlockedChannel(ch)) {
                    executeViolation(player, friendlyModName(ch, ch),
                            "Blocked Plugin Channel: " + ch, strikeOnChannel);
                    if (strikeOnChannel) return;
                    break;
                }
            }
            checkVanillaSpoof(uuid, existingChannels);
        }

        Set<String> nonVanilla = nonVanillaKnownPacks.get(uuid);
        if (nonVanilla != null && !nonVanilla.isEmpty()) {
            for (String ns : nonVanilla) {
                if (isBlockedKnownPackNamespace(ns)) {
                    executeViolation(player, friendlyModName(ns, ns),
                            "Blocked KnownPack Namespace: " + ns, strikeOnChannel);
                    if (strikeOnChannel) return;
                    break;
                }
            }
            if (detectVanillaSpoof && resolvedBrand != null && resolvedBrand.equalsIgnoreCase("vanilla")
                    && flaggedVanillaSpoof.add(uuid)) {
                alertManager.alert(player.getName(), "KnownPacksSpoof",
                        "Khai 'vanilla' nhung SelectKnownPacks ro ri pack mod: &e" + String.join(", ", nonVanilla));
                enrollWatchlist(player, "Spoof:KnownPacks", 30);
            }
        }

        if (bedrockDetector.isPossibleFloodgateSyncError(uuid)) {
            plugin.getLogger().warning("[FloodgateSyncGuard] Player " + player.getName()
                    + " has Floodgate UUID (MSB=0) but FloodgateApi returned false! Check key.pem / send-floodgate-data.");
            recordFloodgateSyncError(player);
            return;
        }

        if (blockFakeBedrockPrefix && bedrockDetector.isFloodgateAvailable()) {
            String fgPrefix = bedrockDetector.getFloodgatePrefix();
            if (!fgPrefix.isEmpty() && player.getName().startsWith(fgPrefix)) {
                if (isFakeBedrockCircuitOpen()) {
                    alertManager.alert(player.getName(), "FakeBedrockPrefix-Degraded",
                            "Tai khoan Java dung prefix '&e" + fgPrefix + "&f' khi CircuitBreaker dang mo -> dua vao Watchlist");
                    enrollWatchlist(player, "Spoof:FakeBedrockPrefix", 45);
                } else {
                    alertManager.alert(player.getName(), "FakeBedrockPrefix",
                            "Tai khoan Java gia prefix Floodgate '&e" + fgPrefix + "&f' -> tu choi ket noi (trung tinh)");
                    player.kickPlayer(alertManager.color(
                            "&c&l[SoraMC] TEN TAI KHOAN KHONG HOP LE\n"
                                    + "&fTai khoan Java khong duoc bat dau bang ky tu &e" + fgPrefix + "&f.\n"
                                    + "&7Vui long doi ten khac truoc khi vao server!"));
                    return;
                }
            }
        }

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline() || player.hasPermission("soracheck.bypass")) return;
            if (bedrockDetector.isBedrock(player) || bedrockDetector.isPossibleFloodgateSyncError(uuid)) return;

            String currentBrand = playerBrands.get(uuid);
            if (currentBrand == null) {
                currentBrand = player.getClientBrandName();
                if (currentBrand != null && !currentBrand.isBlank()) {
                    playerBrands.putIfAbsent(uuid, currentBrand.trim());
                }
            }
            if (currentBrand != null) {
                String lb = currentBrand.toLowerCase(Locale.ROOT);
                if (lb.contains("geyser") || lb.contains("floodgate")) {
                    alertManager.alert(player.getName(), "FakeGeyserBrand",
                            "Java client gia brand Bedrock: &c" + currentBrand + " &7(khong qua FloodgateApi)", false);
                    enrollWatchlist(player, "Spoof:FakeGeyserBrand", 50);
                    if (strikeOnFakeGeyserBrand && !isFakeBedrockCircuitOpen()) {
                        executeViolation(player, "Fake Bedrock (Geyser Spoof)", "FakeGeyserBrand: " + currentBrand, true);
                    }
                }
            }
        }, 20L);

        if (detectVanillaSpoof) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (!player.isOnline() || player.hasPermission("soracheck.bypass") || bedrockDetector.isBedrock(player)) return;
                String currentBrand = playerBrands.get(uuid);
                if (currentBrand == null || currentBrand.isEmpty()) {
                    String paperFallback = player.getClientBrandName();
                    if (paperFallback != null && !paperFallback.isBlank()) {
                        playerBrands.putIfAbsent(uuid, paperFallback.trim());
                        currentBrand = paperFallback.trim();
                    }
                }
                if (currentBrand == null || currentBrand.isEmpty()) {
                    if (flaggedFakeClient.add(uuid)) {
                        alertManager.alert(player.getName(), "MissingBrand",
                                "Java client vao Play Phase nhung KHONG gui goi minecraft:brand");
                        enrollWatchlist(player, "Spoof:MissingBrand", 25);
                    }
                    return;
                }
                String lb = currentBrand.toLowerCase(Locale.ROOT);
                Set<String> chs = playerChannels.getOrDefault(uuid, Collections.emptySet());
                if (lb.startsWith("lunarclient:")) {
                    boolean hasLunar = chs.stream().anyMatch(c -> c.startsWith("lunar:") || c.startsWith("lunarclient:") || c.startsWith("apollo:"));
                    if (!hasLunar && flaggedFakeClient.add(uuid)) {
                        alertManager.alert(player.getName(), "FakeLunarBrand",
                                "Khai brand &e" + currentBrand + " &7nhung KHONG dang ky kenh lunar:apollo / lunarclient:pm");
                        enrollWatchlist(player, "Spoof:FakeLunar", 35);
                    }
                } else if (lb.startsWith("labymod")) {
                    boolean hasLaby = chs.stream().anyMatch(c -> c.startsWith("labymod:") || c.startsWith("labymod3:"));
                    if (!hasLaby && flaggedFakeClient.add(uuid)) {
                        alertManager.alert(player.getName(), "FakeLabyModBrand",
                                "Khai brand &e" + currentBrand + " &7nhung KHONG dang ky kenh labymod:");
                        enrollWatchlist(player, "Spoof:FakeLabyMod", 35);
                    }
                }
            }, 100L);
        }
    }

    public boolean isFakeBedrockCircuitOpen() {
        return circuitBreakerEnabled && System.currentTimeMillis() < fakeBedrockPausedUntilMs;
    }

    public void resetCircuitBreaker() {
        fakeBedrockPausedUntilMs = 0L;
        recentSyncErrorSubnets.clear();
    }

    private void recordFloodgateSyncError(Player player) {
        if (!circuitBreakerEnabled) return;
        long now = System.currentTimeMillis();
        if (lastHealthyBedrockJoinMs > 0L && (now - lastHealthyBedrockJoinMs) < HEALTHY_BEDROCK_WINDOW_MS) {
            return;
        }
        recentSyncErrorSubnets.entrySet().removeIf(e -> (now - e.getValue()) > CIRCUIT_WINDOW_MS);
        String subnet = extractSubnetKey(player.getAddress());
        if (subnet == null) return;
        recentSyncErrorSubnets.put(subnet, now);
        if (recentSyncErrorSubnets.size() >= CIRCUIT_MIN_SUBNETS) {
            fakeBedrockPausedUntilMs = now + CIRCUIT_PAUSE_MS;
            recentSyncErrorSubnets.clear();
            alertManager.alert("SYSTEM", "CircuitBreaker",
                    "Chuyen Anti-FakeBedrock sang che do Watchlist trong 15 phut do >=" + CIRCUIT_MIN_SUBNETS
                            + " dai mang /24 bi loi dong bo Floodgate (MSB==0). Dung /sc resetbreaker sau khi sua key.pem!", false);
        }
    }

    public static String extractSubnetKey(InetSocketAddress addr) {
        if (addr == null || addr.getAddress() == null) return null;
        InetAddress inet = addr.getAddress();
        byte[] raw = inet.getAddress();
        if (raw.length == 4) {
            return (raw[0] & 0xFF) + "." + (raw[1] & 0xFF) + "." + (raw[2] & 0xFF) + ".0/24";
        }
        if (raw.length == 16) {
            return String.format(Locale.ROOT, "%02x%02x:%02x%02x:%02x%02x::/48",
                    raw[0], raw[1], raw[2], raw[3], raw[4], raw[5]);
        }
        return inet.getHostAddress();
    }

    private void enrollWatchlist(Player player, String tag, int weight) {
        WatchlistManager wm = plugin.getWatchlistManager();
        if (wm != null) {
            wm.addToWatchlist(player.getUniqueId(), player.getName(), tag, weight);
        }
    }

    private void executeViolation(Player player, String modName, String reason, boolean doStrike) {
        if (player.hasPermission("soracheck.bypass")) return;
        if (doStrike) {
            if (!plugin.isPlayerAuthenticated(player)) {
                alertManager.alert(player.getName(), "BrandMonitor",
                        "Tu choi ket noi truoc nLogin (chua cong strike): &c" + modName + " &8(" + reason + ")", false);
                player.kickPlayer(alertManager.color(
                        "&c&l[SoraMC] PHAT HIEN MOD/CLIENT CAM\n"
                                + "&fVui long go bo: &c" + modName + " &ftruoc khi vao server!"));
                return;
            }
            strikeManager.recordStrike(player, "BrandMonitor", modName, reason);
        } else {
            alertManager.alert(player.getName(), "BrandMonitor", reason, false);
        }
    }

    private String decodeBrandVarInt(byte[] data) {
        if (data.length == 0) return "";
        int numRead = 0;
        int result = 0;
        while (numRead < data.length && numRead < 5) {
            byte b = data[numRead++];
            result |= (b & 0x7F) << (7 * (numRead - 1));
            if ((b & 0x80) == 0) break;
        }
        int offset = (result > 0 && result == data.length - numRead) ? numRead : 0;
        return new String(data, offset, data.length - offset, StandardCharsets.UTF_8)
                .replaceAll("[\\p{Cntrl}\\p{Cf}]", "").trim();
    }

    public String getBrand(UUID uuid) {
        return playerBrands.getOrDefault(uuid, "unknown");
    }

    public Set<String> getChannels(UUID uuid) {
        Set<String> set = playerChannels.get(uuid);
        return set == null ? Collections.emptySet() : Collections.unmodifiableSet(set);
    }

    @Override
    public void onUserDisconnect(UserDisconnectEvent event) {
        User user = event.getUser();
        if (user == null) return;
        onPlayerQuit(user.getUUID(), user.getName());
    }

    public void onPlayerQuit(UUID uuid, String name) {
        if (uuid != null) {
            activeConnections.remove(uuid);
            playerBrands.remove(uuid);
            playerChannels.remove(uuid);
            nonVanillaKnownPacks.remove(uuid);
            flaggedVanillaSpoof.remove(uuid);
            flaggedFakeClient.remove(uuid);
            flaggedInvalidRegister.remove(uuid);
            flaggedChannelFlood.remove(uuid);
            flaggedBrandChange.remove(uuid);
            pendingViolations.remove(uuid);
        }
        if (name != null && !name.isBlank()) {
            String lower = name.toLowerCase(Locale.ROOT);
            activeUsernames.remove(lower);
            brandsByName.remove(lower);
            channelsByName.remove(lower);
            knownPacksByName.remove(lower);
            pendingViolationsByName.remove(lower);
        }
    }

    public void shutdown() {
        activeConnections.clear();
        activeUsernames.clear();
        playerBrands.clear();
        playerChannels.clear();
        nonVanillaKnownPacks.clear();
        flaggedVanillaSpoof.clear();
        flaggedFakeClient.clear();
        flaggedInvalidRegister.clear();
        flaggedChannelFlood.clear();
        flaggedBrandChange.clear();
        pendingViolations.clear();
        brandsByName.clear();
        channelsByName.clear();
        knownPacksByName.clear();
        pendingViolationsByName.clear();
        recentSyncErrorSubnets.clear();
    }

    private record PendingViolation(String modName, String reason, boolean doStrike) {}
}
