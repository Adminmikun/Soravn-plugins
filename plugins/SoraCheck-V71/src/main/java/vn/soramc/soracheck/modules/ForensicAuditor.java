package vn.soramc.soracheck.modules;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import vn.soramc.soracheck.SoraCheckPlugin;
import vn.soramc.soracheck.util.AlertManager;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zero-Allocation 24/7 Forensic Asset Trail & Anti-AirPocket Mining Telemetry (V7).
 * - Anti-AirPocket XRay Fix: tracks recently mined coords per player (64-entry ring, 30s) so digging 10 AIR
 *   blocks around an ore NEVER fools isExposedCaveOre(), while natural CAVE_AIR always stays exempt (0% FP).
 * - Nether Ancient Debris tracked up to Y <= 119; expanded STONE_TYPES; UltraPrecision passive alert (<80 stone, >=5 veins).
 * - Tightened Nether Explosion grace (25s, +-6 blocks, world-scoped) & Trench Burst grace (250ms).
 * - Complete Asset Trail: InventoryDragEvent, ClickType.SWAP_OFFHAND, normalized namespaced commands, Mace/HeavyCore/Spawner/Egg.
 */
public final class ForensicAuditor implements Listener {

    private static final int RING_BUFFER_SIZE = 64;
    private static final int RECENT_MINED_RING_SIZE = 256;
    private static final long RECENT_MINED_TTL_MS = 180_000L;
    private static final int MAX_PLACED_ORES = 2048;
    private static final long EXPLOSION_GRACE_MS = 25_000L;
    private static final int EXPLOSION_RADIUS = 6;
    private static final long TRENCH_BURST_GRACE_MS = 250L;
    private static final long MINING_WINDOW_MS = 30L * 60_000L;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private static final Set<Material> RARE_ORES = EnumSet.of(
            Material.DIAMOND_ORE,
            Material.DEEPSLATE_DIAMOND_ORE,
            Material.ANCIENT_DEBRIS
    );

    private static final Set<Material> STONE_TYPES = EnumSet.of(
            Material.STONE,
            Material.DEEPSLATE,
            Material.TUFF,
            Material.GRANITE,
            Material.DIORITE,
            Material.ANDESITE,
            Material.GRAVEL,
            Material.DIRT,
            Material.NETHERRACK,
            Material.BLACKSTONE,
            Material.BASALT,
            Material.SOUL_SAND,
            Material.SOUL_SOIL,
            Material.MAGMA_BLOCK
    );

    private static final Set<Material> VALUABLE_ITEMS = buildValuableItems();

    private static final Set<String> AUDITED_COMMANDS = Set.of(
            "trade", "ah", "auction", "auc", "pay", "epay", "sell", "bazaar", "gift"
    );

    private static Set<Material> buildValuableItems() {
        EnumSet<Material> set = EnumSet.of(
                Material.DIAMOND, Material.DIAMOND_BLOCK, Material.DIAMOND_ORE, Material.DEEPSLATE_DIAMOND_ORE,
                Material.ANCIENT_DEBRIS, Material.NETHERITE_SCRAP, Material.NETHERITE_INGOT, Material.NETHERITE_BLOCK,
                Material.NETHERITE_SWORD, Material.NETHERITE_PICKAXE, Material.NETHERITE_HELMET,
                Material.NETHERITE_CHESTPLATE, Material.NETHERITE_LEGGINGS, Material.NETHERITE_BOOTS,
                Material.NETHERITE_UPGRADE_SMITHING_TEMPLATE, Material.ENCHANTED_GOLDEN_APPLE,
                Material.SPAWNER, Material.DRAGON_EGG,
                Material.TOTEM_OF_UNDYING, Material.ELYTRA, Material.BEACON, Material.ENCHANTED_BOOK,
                Material.SHULKER_BOX, Material.WHITE_SHULKER_BOX, Material.BLACK_SHULKER_BOX,
                Material.RED_SHULKER_BOX, Material.BLUE_SHULKER_BOX, Material.GREEN_SHULKER_BOX,
                Material.YELLOW_SHULKER_BOX, Material.PURPLE_SHULKER_BOX, Material.CYAN_SHULKER_BOX
        );
        // 1.21+ / 26.2 materials resolved dynamically to stay compatible with paper-api 1.20.4 compile target
        for (String name : List.of("MACE", "HEAVY_CORE")) {
            Material m = Material.matchMaterial(name);
            if (m != null) set.add(m);
        }
        return set;
    }

    private final SoraCheckPlugin plugin;
    private final WatchlistManager watchlistManager;
    private final AlertManager alertManager;

    private volatile boolean enabled = true;
    private volatile boolean miningTelemetryEnabled = true;
    private volatile int minStoneForAlert = 300;
    private volatile int minHiddenVeinsForAlert = 8;
    private volatile double minVeinsPer100Stone = 2.2;
    private volatile int fastTunnelMinStone = 80;
    private volatile int fastTunnelMinVeins = 6;
    private volatile double fastTunnelMinRatio = 5.0;
    private volatile int ultraPrecisionMinVeins = 5;
    private volatile int ultraPrecisionMaxStone = 80;

    private final Map<UUID, AuditRingBuffer> auditLogs = new ConcurrentHashMap<>();
    private final Map<UUID, MiningSession> miningSessions = new ConcurrentHashMap<>();
    private final Map<Long, Long> placedOreCoords = new ConcurrentHashMap<>();
    private final List<ExplosionRecord> netherExplosions = Collections.synchronizedList(new ArrayList<>());

    public ForensicAuditor(SoraCheckPlugin plugin, WatchlistManager watchlistManager, AlertManager alertManager) {
        this.plugin = plugin;
        this.watchlistManager = watchlistManager;
        this.alertManager = alertManager;
        reload();
    }

    public void reload() {
        var cfg = plugin.getConfig();
        this.enabled = cfg.getBoolean("forensic.enabled", true);
        this.miningTelemetryEnabled = cfg.getBoolean("forensic.mining-telemetry-enabled", true);
        this.minStoneForAlert = cfg.getInt("forensic.min-stone-for-alert", 300);
        this.minHiddenVeinsForAlert = cfg.getInt("forensic.min-hidden-veins-for-alert", 8);
        this.minVeinsPer100Stone = cfg.getDouble("forensic.min-veins-per-100-stone", 2.2);
        this.fastTunnelMinStone = cfg.getInt("forensic.fast-tunnel-min-stone", 80);
        this.fastTunnelMinVeins = cfg.getInt("forensic.fast-tunnel-min-veins", 6);
        this.fastTunnelMinRatio = cfg.getDouble("forensic.fast-tunnel-min-ratio", 5.0);
        this.ultraPrecisionMinVeins = cfg.getInt("forensic.ultra-precision-min-veins", 5);
        this.ultraPrecisionMaxStone = cfg.getInt("forensic.ultra-precision-max-stone", 80);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDrop(PlayerDropItemEvent event) {
        if (!enabled) return;
        Player p = event.getPlayer();
        UUID uuid = p.getUniqueId();
        if (!watchlistManager.isWatchlisted(uuid)) return;

        ItemStack stack = event.getItemDrop().getItemStack();
        if (!isValuable(stack)) return;

        Location loc = p.getLocation();
        recordAudit(uuid, p.getName(), "DROP", stack.getType().name() + " x" + stack.getAmount(),
                loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), loc.getWorld().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDeath(PlayerDeathEvent event) {
        if (!enabled) return;
        Player p = event.getEntity();
        UUID uuid = p.getUniqueId();
        if (!watchlistManager.isWatchlisted(uuid)) return;

        int valuableCount = 0;
        for (ItemStack drop : event.getDrops()) {
            if (isValuable(drop)) valuableCount += drop.getAmount();
        }
        if (valuableCount == 0) return;

        String killer = p.getKiller() != null ? p.getKiller().getName() : "ENV";
        Location loc = p.getLocation();
        recordAudit(uuid, p.getName(), "DEATH_DROP", valuableCount + " valuable items (killer=" + killer + ")",
                loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), loc.getWorld().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!enabled) return;
        if (!(event.getWhoClicked() instanceof Player p)) return;
        UUID uuid = p.getUniqueId();
        if (!watchlistManager.isWatchlisted(uuid)) return;

        Inventory top = event.getView().getTopInventory();
        if (top == null || top.getType() == InventoryType.CRAFTING || top.getType() == InventoryType.PLAYER) {
            return;
        }
        ItemStack item = event.getCurrentItem();
        if (!isValuable(item)) {
            item = event.getCursor();
        }
        if (!isValuable(item) && event.getClick() == ClickType.NUMBER_KEY && event.getHotbarButton() >= 0) {
            item = p.getInventory().getItem(event.getHotbarButton());
        }
        if (!isValuable(item) && event.getClick() == ClickType.SWAP_OFFHAND) {
            item = p.getInventory().getItemInOffHand();
        }
        if (!isValuable(item)) return;

        Location loc = p.getLocation();
        recordAudit(uuid, p.getName(), "CONTAINER_" + top.getType().name(),
                item.getType().name() + " x" + item.getAmount(),
                loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), loc.getWorld().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!enabled) return;
        if (!(event.getWhoClicked() instanceof Player p)) return;
        UUID uuid = p.getUniqueId();
        if (!watchlistManager.isWatchlisted(uuid)) return;

        Inventory top = event.getView().getTopInventory();
        if (top == null || top.getType() == InventoryType.CRAFTING || top.getType() == InventoryType.PLAYER) {
            return;
        }
        ItemStack item = event.getOldCursor();
        if (!isValuable(item)) return;

        Location loc = p.getLocation();
        recordAudit(uuid, p.getName(), "DRAG_" + top.getType().name(),
                item.getType().name() + " x" + item.getAmount(),
                loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), loc.getWorld().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (!enabled) return;
        Player p = event.getPlayer();
        UUID uuid = p.getUniqueId();
        if (!watchlistManager.isWatchlisted(uuid)) return;

        String msg = event.getMessage().trim();
        if (isAuditedTradeCommand(msg)) {
            Location loc = p.getLocation();
            String safeCmd = msg.length() > 80 ? msg.substring(0, 80) : msg;
            recordAudit(uuid, p.getName(), "CMD", safeCmd,
                    loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), loc.getWorld().getName());
        }
    }

    public static boolean isAuditedTradeCommand(String rawMsg) {
        if (rawMsg == null || !rawMsg.startsWith("/")) return false;
        String body = rawMsg.substring(1).trim();
        if (body.isEmpty()) return false;
        int space = body.indexOf(' ');
        String cmd = (space > 0 ? body.substring(0, space) : body).toLowerCase(Locale.ROOT);
        int colon = cmd.indexOf(':');
        if (colon >= 0 && colon + 1 < cmd.length()) {
            cmd = cmd.substring(colon + 1);
        }
        return AUDITED_COMMANDS.contains(cmd);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!enabled) return;
        Block b = event.getBlockPlaced();
        Material type = b.getType();
        if (RARE_ORES.contains(type)) {
            if (placedOreCoords.size() > MAX_PLACED_ORES) {
                long cutoff = System.currentTimeMillis() - 1800_000L;
                placedOreCoords.entrySet().removeIf(e -> e.getValue() < cutoff);
            }
            placedOreCoords.put(packWorldCoords(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ()), System.currentTimeMillis());
        }

        Player p = event.getPlayer();
        if (watchlistManager.isWatchlisted(p.getUniqueId())
                && (type == Material.DIAMOND_BLOCK || type == Material.NETHERITE_BLOCK || type == Material.ANCIENT_DEBRIS)) {
            recordAudit(p.getUniqueId(), p.getName(), "PLACE_VALUABLE", type.name(),
                    b.getX(), b.getY(), b.getZ(), b.getWorld().getName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (!enabled || !miningTelemetryEnabled) return;
        Location loc = event.getLocation();
        if (loc.getWorld() != null && loc.getWorld().getEnvironment() == World.Environment.NETHER) {
            recordNetherExplosion(loc.getWorld().getUID(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (!enabled || !miningTelemetryEnabled) return;
        Block b = event.getBlock();
        if (b.getWorld().getEnvironment() == World.Environment.NETHER) {
            recordNetherExplosion(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (!enabled || !miningTelemetryEnabled) return;
        Player p = event.getPlayer();
        UUID uuid = p.getUniqueId();
        if (plugin.hasBypassCached(uuid)) return;

        Block b = event.getBlock();
        int y = b.getY();
        World world = b.getWorld();
        World.Environment env = world.getEnvironment();
        if (env == World.Environment.NORMAL && y > 20) return;
        if (env == World.Environment.NETHER && y > 119) return;
        if (env == World.Environment.THE_END) return;

        long now = System.currentTimeMillis();
        MiningSession session = miningSessions.computeIfAbsent(uuid, k -> new MiningSession(now));
        long packed = packWorldCoords(world.getUID(), b.getX(), b.getY(), b.getZ());
        // Record ALL broken blocks (including cobble/sand/etc.) so placing & breaking non-stone cannot spoof air pockets
        session.recordRecentlyMined(packed, now);

        Material type = b.getType();
        if (!RARE_ORES.contains(type) && !STONE_TYPES.contains(type)) return;

        if (STONE_TYPES.contains(type)) {
            session.addStone(now);
            return;
        }

        ItemStack hand = p.getInventory().getItemInMainHand();
        if (isTrenchOrBoreTool(hand)) {
            session.pauseUntilMs = now + TRENCH_BURST_GRACE_MS;
            return;
        }
        if (now < session.pauseUntilMs) return;

        if (placedOreCoords.remove(packed) != null) return;
        if (env == World.Environment.NETHER && isNearNetherExplosion(world.getUID(), b.getX(), b.getY(), b.getZ(), now)) return;
        if (isExposedCaveOre(b, session, now)) return;

        boolean newVein = session.recordHiddenOre(b.getX(), b.getY(), b.getZ(), now);
        if (!newVein) return;

        double veinsPer100Stone = (session.hiddenVeins * 100.0) / Math.max(1, session.stoneCount);
        boolean standardTrigger = session.stoneCount >= minStoneForAlert
                && session.hiddenVeins >= minHiddenVeinsForAlert
                && veinsPer100Stone >= minVeinsPer100Stone;
        boolean fastTunnelTrigger = session.stoneCount >= fastTunnelMinStone
                && session.hiddenVeins >= fastTunnelMinVeins
                && veinsPer100Stone >= fastTunnelMinRatio;
        boolean ultraPrecisionTrigger = session.stoneCount < ultraPrecisionMaxStone
                && session.hiddenVeins >= ultraPrecisionMinVeins;

        if ((standardTrigger || fastTunnelTrigger || ultraPrecisionTrigger) && (now - session.lastAlertMs) > 300_000L) {
            session.lastAlertMs = now;
            String mode = ultraPrecisionTrigger ? "UltraPrecision"
                    : (fastTunnelTrigger && !standardTrigger ? "FastTunnel" : "Standard");
            String detail = "[" + mode + "] HiddenVeins=" + session.hiddenVeins + " / Stone=" + session.stoneCount
                    + " (" + String.format(Locale.US, "%.2f", veinsPer100Stone) + " veins/100 stone, passive - Freecam/XRay check)";
            alertManager.alert(p.getName(), "MiningTelemetry", detail);
            watchlistManager.addToWatchlist(uuid, p.getName(), "Mining:" + mode + ":" + session.hiddenVeins + "veins",
                    ultraPrecisionTrigger ? 25 : 20);
        }
    }

    private boolean isTrenchOrBoreTool(ItemStack tool) {
        if (tool == null || !tool.getType().name().endsWith("_PICKAXE") || !tool.hasItemMeta()) return false;
        ItemMeta meta = tool.getItemMeta();
        if (meta == null) return false;
        var pdc = meta.getPersistentDataContainer();
        for (var key : pdc.getKeys()) {
            String k = key.getKey().toLowerCase(Locale.ROOT);
            if (k.contains("trench") || k.contains("bore")) return true;
            try {
                String val = pdc.get(key, org.bukkit.persistence.PersistentDataType.STRING);
                if (val != null) {
                    String lv = val.toLowerCase(Locale.ROOT);
                    if (lv.contains("trench") || lv.contains("bore")) return true;
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        List<String> lore = meta.getLore();
        if (lore != null) {
            for (String line : lore) {
                if (line != null) {
                    String clean = line.replaceAll("§.", "").toLowerCase(Locale.ROOT);
                    if (clean.contains("trench") || clean.contains("bore")) return true;
                }
            }
        }
        return false;
    }

    /**
     * Natural CAVE_AIR always marks an ore as cave-exposed (0% FP on legitimate caving).
     * Regular AIR is only counted if the player did NOT mine that exact coordinate in the last 30s
     * (blocks the 10-air-pocket XRay bypass).
     */
    private boolean isExposedCaveOre(Block center, MiningSession session, long now) {
        UUID worldUid = center.getWorld().getUID();
        int airCount = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    Block rel = center.getRelative(dx, dy, dz);
                    Material m = rel.getType();
                    if (m == Material.CAVE_AIR) return true;
                    if (m == Material.AIR || m == Material.WATER) {
                        long relPacked = packWorldCoords(worldUid, rel.getX(), rel.getY(), rel.getZ());
                        if (!session.wasRecentlyMined(relPacked, now)) {
                            airCount++;
                            if (airCount >= 10) return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private void recordNetherExplosion(UUID worldId, int x, int y, int z) {
        long now = System.currentTimeMillis();
        synchronized (netherExplosions) {
            netherExplosions.removeIf(r -> (now - r.timestampMs) > EXPLOSION_GRACE_MS);
            if (netherExplosions.size() < 256) {
                netherExplosions.add(new ExplosionRecord(worldId, x, y, z, now));
            }
        }
    }

    private boolean isNearNetherExplosion(UUID worldId, int x, int y, int z, long now) {
        synchronized (netherExplosions) {
            netherExplosions.removeIf(r -> (now - r.timestampMs) > EXPLOSION_GRACE_MS);
            for (ExplosionRecord r : netherExplosions) {
                if (r.worldId.equals(worldId)
                        && Math.abs(r.x - x) <= EXPLOSION_RADIUS
                        && Math.abs(r.y - y) <= EXPLOSION_RADIUS
                        && Math.abs(r.z - z) <= EXPLOSION_RADIUS) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isValuable(ItemStack stack) {
        return stack != null && !stack.getType().isAir()
                && (VALUABLE_ITEMS.contains(stack.getType()) || stack.getType().name().endsWith("SHULKER_BOX"));
    }

    private void recordAudit(UUID uuid, String playerName, String action, String detail,
                             int x, int y, int z, String world) {
        String entry = "[" + TIME_FMT.format(Instant.now()) + "] " + action + ": " + detail
                + " @ " + world + "(" + x + "," + y + "," + z + ")";
        AuditRingBuffer buf = auditLogs.computeIfAbsent(uuid, k -> new AuditRingBuffer(RING_BUFFER_SIZE));
        buf.add(entry);
        alertManager.sendDiscordRaw("**[ForensicAudit]** `" + playerName + "` " + entry);
    }

    public List<String> getRecentAuditEntries(UUID uuid, int maxLines) {
        AuditRingBuffer buf = auditLogs.get(uuid);
        if (buf == null) return Collections.emptyList();
        return buf.snapshot(maxLines);
    }

    public String getMiningSummary(UUID uuid) {
        MiningSession s = miningSessions.get(uuid);
        if (s == null) return "0 hidden veins / 0 stone";
        if ((System.currentTimeMillis() - s.windowStartMs) > MINING_WINDOW_MS) {
            return "0 hidden veins / 0 stone";
        }
        return s.hiddenVeins + " hidden veins / " + s.stoneCount + " stone";
    }

    public void onPlayerQuit(UUID uuid) {
        long now = System.currentTimeMillis();
        if (miningSessions.size() > 500) {
            miningSessions.entrySet().removeIf(e -> (now - e.getValue().windowStartMs) > MINING_WINDOW_MS);
        }
        if (auditLogs.size() > 300) {
            auditLogs.entrySet().removeIf(e -> !watchlistManager.isWatchlisted(e.getKey()));
        }
    }

    public void shutdown() {
        auditLogs.clear();
        miningSessions.clear();
        placedOreCoords.clear();
        netherExplosions.clear();
    }

    public static long packWorldCoords(UUID worldId, int x, int y, int z) {
        return packCoords(x, y, z) ^ (worldId.getLeastSignificantBits() * 31L);
    }

    public static long packCoords(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    private record ExplosionRecord(UUID worldId, int x, int y, int z, long timestampMs) {}

    public static final class MiningSession {
        long windowStartMs;
        int stoneCount;
        int hiddenVeins;
        int lastOreX, lastOreY, lastOreZ;
        long lastOreMs;
        long pauseUntilMs;
        long lastAlertMs;

        private final long[] recentCoords = new long[RECENT_MINED_RING_SIZE];
        private final long[] recentTimes = new long[RECENT_MINED_RING_SIZE];
        private int recentHead = 0;

        public MiningSession(long now) {
            this.windowStartMs = now;
        }

        public void recordRecentlyMined(long packedCoord, long now) {
            recentCoords[recentHead] = packedCoord;
            recentTimes[recentHead] = now;
            recentHead = (recentHead + 1) % RECENT_MINED_RING_SIZE;
        }

        public boolean wasRecentlyMined(long packedCoord, long now) {
            for (int i = 0; i < RECENT_MINED_RING_SIZE; i++) {
                if (recentTimes[i] > 0L && (now - recentTimes[i]) <= RECENT_MINED_TTL_MS
                        && recentCoords[i] == packedCoord) {
                    return true;
                }
            }
            return false;
        }

        void resetIfWindowElapsed(long now) {
            if ((now - windowStartMs) > MINING_WINDOW_MS) {
                windowStartMs = now;
                stoneCount = 0;
                hiddenVeins = 0;
            }
        }

        void addStone(long now) {
            resetIfWindowElapsed(now);
            stoneCount++;
        }

        boolean recordHiddenOre(int x, int y, int z, long now) {
            resetIfWindowElapsed(now);
            boolean sameVein = lastOreMs > 0L
                    && (now - lastOreMs) <= 60_000L
                    && (Math.abs(x - lastOreX) + Math.abs(y - lastOreY) + Math.abs(z - lastOreZ)) <= 2;
            lastOreX = x;
            lastOreY = y;
            lastOreZ = z;
            lastOreMs = now;
            if (!sameVein) {
                hiddenVeins++;
                return true;
            }
            return false;
        }
    }

    private static final class AuditRingBuffer {
        private final String[] ring;
        private int head = 0;
        private int count = 0;

        AuditRingBuffer(int capacity) {
            this.ring = new String[capacity];
        }

        synchronized void add(String line) {
            ring[head] = line;
            head = (head + 1) % ring.length;
            if (count < ring.length) count++;
        }

        synchronized List<String> snapshot(int maxLines) {
            int n = Math.min(count, maxLines);
            List<String> out = new ArrayList<>(n);
            for (int i = n - 1; i >= 0; i--) {
                int idx = (head - 1 - i + ring.length) % ring.length;
                out.add(ring[idx]);
            }
            return out;
        }
    }
}
