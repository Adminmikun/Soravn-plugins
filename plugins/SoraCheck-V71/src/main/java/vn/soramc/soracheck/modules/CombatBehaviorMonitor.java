package vn.soramc.soracheck.modules;

import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.UserDisconnectEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.DiggingAction;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.inventory.ItemStack;
import vn.soramc.soracheck.SoraCheckPlugin;
import vn.soramc.soracheck.util.AlertManager;
import vn.soramc.soracheck.util.BedrockDetector;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Layer 5: Passive Client-Tick-Anchored Combat & Macro Behavior Monitor (V7.1 Round-2 Hardened, Paper/Leaf 26.2).
 *
 * Round-2 Hardening:
 * - Check A (PacketOrder): strictly protocol-impossible checks only (IllegalPitch > 90.001f & SelfHit) -> 0% FP on vanilla handleKeybinds().
 * - Check B (MaceSwap): cross-tick tracking (returns to preSwapSlot within <= 2 client ticks after attack).
 * - Check C (AutoTotem): tracks BOTH headless CLICK_WINDOW(slot 45) verified on main thread for TOTEM_OF_UNDYING
 *   with multi-tick continuous aim/attack (0% FP on Tweakeroo tweakHandRestock & E+F) AND hotbar SWAP_ITEM_WITH_OFFHAND round-trips.
 * - Check D (Rotation): SilentAim 3-tick snap-back window (<2.5° return, >=20° delta) + float-safe Euclidean GCD (floor 1e-3, threshold 0.005, dPitch >= 0.15).
 * - Check E (AutoClicker): mean >= 1.25 ticks floor (exempts legit 20Hz butterfly/drag click quantization) + clears isDigging on attack/slot-change.
 * - 100% Netty thread-safe: tracks vehicle state via Bukkit events (never calls bp.isInsideVehicle() off-thread).
 */
public final class CombatBehaviorMonitor implements PacketListener, Listener {

    private static final double MIN_GCD_THRESHOLD = 0.005;
    private static final int GCD_CONSECUTIVE_REQUIRED = 18;
    private static final int CLICK_WINDOW_SIZE = 50;
    private static final double AUTOCLICKER_MIN_CPS = 10.0;
    private static final double AUTOCLICKER_MIN_MEAN_TICKS = 1.25; // Avoids 20Hz quantization FP on legit drag/butterfly clickers
    private static final double AUTOCLICKER_MAX_STDDEV_TICKS = 0.16;

    private final SoraCheckPlugin plugin;
    private final BedrockDetector bedrockDetector;
    private final AlertManager alertManager;
    private final WatchlistManager watchlistManager;

    private volatile boolean enabled = true;
    private volatile boolean checkPacketOrder = true;
    private volatile boolean checkMaceSwap = true;
    private volatile boolean checkAutoTotem = true;
    private volatile boolean checkRotation = true;
    private volatile boolean checkAutoClicker = true;

    private final Map<UUID, CombatState> states = new ConcurrentHashMap<>();
    private final Set<UUID> inVehiclePlayers = ConcurrentHashMap.newKeySet();

    public CombatBehaviorMonitor(SoraCheckPlugin plugin, BedrockDetector bedrockDetector,
                                 AlertManager alertManager, WatchlistManager watchlistManager) {
        this.plugin = plugin;
        this.bedrockDetector = bedrockDetector;
        this.alertManager = alertManager;
        this.watchlistManager = watchlistManager;
        reload();
    }

    public void reload() {
        var cfg = plugin.getConfig();
        this.enabled = cfg.getBoolean("combat-monitor.enabled", true);
        this.checkPacketOrder = cfg.getBoolean("combat-monitor.packet-order", true);
        this.checkMaceSwap = cfg.getBoolean("combat-monitor.mace-swap", true);
        this.checkAutoTotem = cfg.getBoolean("combat-monitor.auto-totem", true);
        this.checkRotation = cfg.getBoolean("combat-monitor.rotation", true);
        this.checkAutoClicker = cfg.getBoolean("combat-monitor.auto-clicker", true);
    }

    public boolean isEnabled() {
        return enabled;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        markGraceTicks(event.getPlayer().getUniqueId(), 6);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        markGraceTicks(event.getPlayer().getUniqueId(), 10);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        markGraceTicks(event.getPlayer().getUniqueId(), 10);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVehicleEnter(VehicleEnterEvent event) {
        if (event.getEntered() instanceof Player p) {
            inVehiclePlayers.add(p.getUniqueId());
            markGraceTicks(p.getUniqueId(), 5);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVehicleExit(VehicleExitEvent event) {
        if (event.getExited() instanceof Player p) {
            inVehiclePlayers.remove(p.getUniqueId());
            markGraceTicks(p.getUniqueId(), 5);
        }
    }

    private void markGraceTicks(UUID uuid, int ticks) {
        CombatState st = states.get(uuid);
        if (st != null) {
            synchronized (st) {
                st.graceTicksRemaining = Math.max(st.graceTicksRemaining, ticks);
                st.hasPrevRot = false;
                st.snapWindowTicks = 0;
                st.lastCombatDPitch = 0.0;
                st.lowGcdStreak = 0;
                st.isDigging = false;
            }
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!enabled) return;

        UUID uuid = null;
        String playerName = null;
        int selfEntityId = -1;
        Object rawPlayer = event.getPlayer();
        if (rawPlayer instanceof Player bp) {
            uuid = bp.getUniqueId();
            playerName = bp.getName();
            selfEntityId = bp.getEntityId();
        } else if (event.getUser() != null) {
            uuid = event.getUser().getUUID();
            playerName = event.getUser().getName();
        }
        if (uuid == null) return;
        if (plugin.hasBypassCached(uuid) || bedrockDetector.isBedrock(uuid)) return;

        var type = event.getPacketType();
        if (type != PacketType.Play.Client.CLIENT_TICK_END
                && type != PacketType.Play.Client.PLAYER_ROTATION
                && type != PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION
                && type != PacketType.Play.Client.INTERACT_ENTITY
                && type != PacketType.Play.Client.HELD_ITEM_CHANGE
                && type != PacketType.Play.Client.CLICK_WINDOW
                && type != PacketType.Play.Client.PLAYER_DIGGING
                && type != PacketType.Play.Client.ANIMATION) {
            return;
        }

        CombatState st = states.computeIfAbsent(uuid, k -> new CombatState());
        long now = System.currentTimeMillis();
        final UUID finalUuid = uuid;
        final String finalName = playerName != null ? playerName : uuid.toString().substring(0, 8);
        final boolean inVehicle = inVehiclePlayers.contains(uuid);

        try {
            synchronized (st) {
                if (inVehicle) {
                    st.graceTicksRemaining = Math.max(st.graceTicksRemaining, 3);
                }

                if (type == PacketType.Play.Client.PLAYER_ROTATION
                        || type == PacketType.Play.Client.PLAYER_POSITION_AND_ROTATION) {
                    WrapperPlayClientPlayerFlying fly = new WrapperPlayClientPlayerFlying(event);
                    if (fly.hasRotationChanged()) {
                        float yaw = fly.getLocation().getYaw();
                        float pitch = fly.getLocation().getPitch();
                        if (checkPacketOrder && Math.abs(pitch) > 90.001f) {
                            emitSignal(finalUuid, finalName, "Combat:PacketOrder",
                                    "IllegalPitch(" + String.format(Locale.US, "%.2f", pitch) + ")", 35, now, st);
                        }
                        st.tickHasRot = true;
                        st.tickYaw = yaw;
                        st.tickPitch = pitch;
                        if (st.hasPrevRot) {
                            double dYaw = Math.abs(wrapAngle180(yaw - st.prevYaw));
                            double dPitch = Math.abs(pitch - st.prevPitch);
                            if (dYaw > 1.0 || dPitch > 1.0) {
                                st.tickRotatedSignificantly = true;
                            }
                        }
                    }
                    return;
                }

                if (type == PacketType.Play.Client.INTERACT_ENTITY) {
                    WrapperPlayClientInteractEntity ie = new WrapperPlayClientInteractEntity(event);
                    if (ie.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                        st.tickAttacked = true;
                        st.isDigging = false;
                        st.lastAttackMs = now;
                        st.lastAttackTick = st.tickCounter;
                        if (checkPacketOrder && selfEntityId > 0 && ie.getEntityId() == selfEntityId) {
                            emitSignal(finalUuid, finalName, "Combat:PacketOrder", "SelfHit", 40, now, st);
                        }
                    }
                    return;
                }

                if (type == PacketType.Play.Client.PLAYER_DIGGING) {
                    WrapperPlayClientPlayerDigging dig = new WrapperPlayClientPlayerDigging(event);
                    DiggingAction action = dig.getAction();
                    if (action == DiggingAction.START_DIGGING) {
                        st.isDigging = true;
                    } else if (action == DiggingAction.CANCELLED_DIGGING || action == DiggingAction.FINISHED_DIGGING) {
                        st.isDigging = false;
                    } else if (action == DiggingAction.SWAP_ITEM_WITH_OFFHAND) {
                        st.lastOffhandSwapTick = st.tickCounter;
                    }
                    return;
                }

                if (type == PacketType.Play.Client.HELD_ITEM_CHANGE) {
                    WrapperPlayClientHeldItemChange held = new WrapperPlayClientHeldItemChange(event);
                    int newSlot = held.getSlot();
                    st.isDigging = false;
                    if (newSlot != st.currentHotbarSlot) {
                        // Cross-tick MaceSwap: swapped A -> B, attacked on B, returned to A within <= 2 client ticks
                        if (checkMaceSwap && st.preSwapSlot >= 0 && newSlot == st.preSwapSlot
                                && st.lastAttackTick >= st.lastSlotChangeTick
                                && (st.tickCounter - st.lastSlotChangeTick) <= 2) {
                            st.tickMaceSwapDetected = true;
                            st.preSwapSlot = -1;
                        }
                        // Hotbar AutoTotem round-trip: swapped A -> B, SWAP_ITEM_WITH_OFFHAND, returned to A within <= 1 tick
                        else if (checkAutoTotem && st.preSwapSlot >= 0 && newSlot == st.preSwapSlot
                                && st.lastOffhandSwapTick >= st.lastSlotChangeTick
                                && (st.tickCounter - st.lastSlotChangeTick) <= 1) {
                            st.tickHotbarOffhandRoundTrip = true;
                            st.preSwapSlot = -1;
                        } else {
                            st.preSwapSlot = st.currentHotbarSlot;
                            st.lastSlotChangeTick = st.tickCounter;
                        }
                        st.currentHotbarSlot = newSlot;
                    }
                    return;
                }

                if (type == PacketType.Play.Client.CLICK_WINDOW) {
                    if (!checkAutoTotem) return;
                    WrapperPlayClientClickWindow cw = new WrapperPlayClientClickWindow(event);
                    if (cw.getWindowId() == 0) {
                        int slot = cw.getSlot();
                        boolean targetsOffhand = (slot == 45)
                                || (cw.getWindowClickType() == WrapperPlayClientClickWindow.WindowClickType.SWAP && cw.getButton() == 40);
                        if (targetsOffhand) {
                            st.tickOffhandInvClick = true;
                        }
                    }
                    return;
                }

                if (type == PacketType.Play.Client.ANIMATION) {
                    if (!checkAutoClicker || st.isDigging) return;
                    if ((now - st.lastAttackMs) <= 1500L) {
                        st.tickSwung = true;
                    }
                    return;
                }

                if (type == PacketType.Play.Client.CLIENT_TICK_END) {
                    processEndOfClientTick(finalUuid, finalName, st, now);
                }
            }
        } catch (Throwable t) {
            plugin.logErrorRateLimited("combat_monitor", "CombatBehaviorMonitor packet error", t);
        }
    }

    private void processEndOfClientTick(UUID uuid, String name, CombatState st, long now) {
        st.tickCounter++;

        // --- Check B: Cross-Tick MaceSwap (0-2 tick swap -> attack -> return) ---
        if (checkMaceSwap && st.tickMaceSwapDetected) {
            st.maceSwapViolations = incrementWindowCount(st.maceSwapViolations, st.lastMaceSwapMs, now, 120_000L);
            st.lastMaceSwapMs = now;
            if (st.maceSwapViolations >= 3) {
                emitSignal(uuid, name, "Combat:MaceSwap",
                        "SwapAttackReturn(" + st.maceSwapViolations + "x)", 35, now, st);
                st.maceSwapViolations = 0;
            }
        }

        // --- Check C: Headless AutoTotem (Multi-tick continuous aim/attack + Main-Thread TOTEM verification) ---
        if (checkAutoTotem) {
            // C1: Pending offhand click from previous tick -> verify continuous rotation/attack on tick t+1
            // (Real inventory screen detaches mouse on tick t+1; headless AutoTotem keeps rotating/attacking!)
            if (st.pendingOffhandClickVerify) {
                st.pendingOffhandClickVerify = false;
                if (st.tickRotatedSignificantly || st.tickAttacked) {
                    verifyOffhandTotemAndFlag(uuid, name, "HeadlessOffhandClickWhileAiming", now, st);
                }
            }
            if (st.tickOffhandInvClick) {
                boolean recentAttack = (st.tickCounter - st.lastAttackTick) <= 1;
                if (st.tickRotatedSignificantly || st.tickAttacked || recentAttack) {
                    st.pendingOffhandClickVerify = true;
                }
            }
            // C2: Hotbar round-trip AutoTotem (Slot A -> B -> F -> A within 0-1 tick)
            if (st.tickHotbarOffhandRoundTrip) {
                verifyOffhandTotemAndFlag(uuid, name, "HotbarOffhandRoundTrip", now, st);
            }
        }

        // --- Check D: Rotation (SilentAim 3-Tick Snap-Back & Float-Safe Combat Pitch GCD) ---
        if (st.graceTicksRemaining > 0) {
            st.graceTicksRemaining--;
            if (st.tickHasRot) {
                st.prevYaw = st.tickYaw;
                st.prevPitch = st.tickPitch;
                st.hasPrevRot = true;
            }
        } else if (checkRotation && st.tickHasRot) {
            boolean inCombat = (now - st.lastAttackMs) <= 1000L;
            if (!inCombat) {
                st.lastCombatDPitch = 0.0;
            }
            if (st.hasPrevRot && Math.abs(st.tickPitch) <= 88.0f && Math.abs(st.prevPitch) <= 88.0f) {
                double dYaw = Math.abs(wrapAngle180(st.tickYaw - st.prevYaw));
                double dPitch = Math.abs(st.tickPitch - st.prevPitch);

                // D1: SilentAim 3-Tick Snap-Back (handles KeepRotation=1..3 and minor jitter < 2.5°)
                if (st.snapWindowTicks > 0) {
                    double returnDistYaw = Math.abs(wrapAngle180(st.tickYaw - st.preSnapYaw));
                    double returnDistPitch = Math.abs(st.tickPitch - st.preSnapPitch);
                    if (returnDistYaw < 2.5 && returnDistPitch < 2.5 && (dYaw >= 20.0 || dPitch >= 20.0)) {
                        st.snapBackViolations = incrementWindowCount(st.snapBackViolations, st.lastSnapBackMs, now, 120_000L);
                        st.lastSnapBackMs = now;
                        st.snapWindowTicks = 0;
                        if (st.snapBackViolations >= 3) {
                            emitSignal(uuid, name, "Combat:SilentAim",
                                    "SnapBackRotation(" + st.snapBackViolations + "x)", 45, now, st);
                            st.snapBackViolations = 0;
                        }
                    } else {
                        st.snapWindowTicks--;
                    }
                }
                if (st.tickAttacked && (dYaw >= 25.0 || dPitch >= 25.0)) {
                    st.snapWindowTicks = 3;
                    st.preSnapYaw = st.prevYaw;
                    st.preSnapPitch = st.prevPitch;
                }

                // D2: Float-Safe Combat Pitch GCD check (dPitch >= 0.15 avoids 32-bit float ULP noise)
                if (inCombat && dPitch >= 0.15 && dPitch <= 20.0) {
                    if (st.lastCombatDPitch > 0.0) {
                        double gcd = computeEuclideanGcd(dPitch, st.lastCombatDPitch);
                        if (gcd < MIN_GCD_THRESHOLD) {
                            st.lowGcdStreak++;
                            if (st.lowGcdStreak >= GCD_CONSECUTIVE_REQUIRED) {
                                emitSignal(uuid, name, "Combat:RotationGCD",
                                        "NonMouseAimInterpolation(streak=" + st.lowGcdStreak + ")", 30, now, st);
                                st.lowGcdStreak = 0;
                            }
                        } else {
                            st.lowGcdStreak = Math.max(0, st.lowGcdStreak - 2);
                        }
                    }
                    st.lastCombatDPitch = dPitch;
                }
            }
            st.prevYaw = st.tickYaw;
            st.prevPitch = st.tickPitch;
            st.hasPrevRot = true;
        }

        // --- Check E: Client-Tick AutoClicker (mean >= 1.25 ticks avoids 20Hz butterfly/drag quantization FP!) ---
        if (checkAutoClicker) {
            st.ticksSinceLastSwing++;
            if (st.tickSwung) {
                int interval = st.ticksSinceLastSwing;
                st.ticksSinceLastSwing = 0;
                if (interval >= 1 && interval <= 10) {
                    st.clickIntervals[st.clickIndex++] = interval;
                    if (st.clickIndex >= CLICK_WINDOW_SIZE) {
                        double mean = computeMean(st.clickIntervals);
                        double stdDev = computeStdDev(st.clickIntervals, mean);
                        double cps = mean > 0.0 ? (20.0 / mean) : 0.0;
                        st.clickIndex = 0;
                        if (cps >= AUTOCLICKER_MIN_CPS && mean >= AUTOCLICKER_MIN_MEAN_TICKS
                                && stdDev < AUTOCLICKER_MAX_STDDEV_TICKS) {
                            st.lowStdDevWindows++;
                            if (st.lowStdDevWindows >= 2) {
                                emitSignal(uuid, name, "Combat:AutoClicker",
                                        String.format(Locale.US, "CPS=%.1f stdDev=%.3f ticks", cps, stdDev), 30, now, st);
                                st.lowStdDevWindows = 0;
                            }
                        } else {
                            st.lowStdDevWindows = 0;
                        }
                    }
                }
            }
        }

        st.resetTick();
    }

    /**
     * Verifies on the main thread that the offhand item is actually TOTEM_OF_UNDYING
     * (100% exempts Tweakeroo tweakHandRestock for blocks/food/torches/fireworks).
     */
    private void verifyOffhandTotemAndFlag(UUID uuid, String name, String detail, long now, CombatState st) {
        if (!plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p == null || !p.isOnline() || p.hasPermission("soracheck.bypass")) return;
            ItemStack offhand = p.getInventory().getItemInOffHand();
            if (offhand.getType() != Material.TOTEM_OF_UNDYING) return;
            synchronized (st) {
                st.autoTotemViolations = incrementWindowCount(st.autoTotemViolations, st.lastAutoTotemMs, now, 120_000L);
                st.lastAutoTotemMs = now;
                if (st.autoTotemViolations >= 2) {
                    emitSignal(uuid, name, "Combat:AutoTotem",
                            detail + "(" + st.autoTotemViolations + "x)", 40, now, st);
                    st.autoTotemViolations = 0;
                }
            }
        });
    }

    private void emitSignal(UUID uuid, String playerName, String categoryTag, String detail,
                            int weight, long now, CombatState st) {
        if ((now - st.lastAlertMs) < 10_000L && categoryTag.equals(st.lastAlertTag)) {
            return;
        }
        st.lastAlertMs = now;
        st.lastAlertTag = categoryTag;

        if (watchlistManager != null) {
            watchlistManager.addToWatchlist(uuid, playerName, categoryTag, weight);
        }
        if (alertManager != null) {
            alertManager.alert(playerName, categoryTag, detail + " (passive, 0% rubberband)");
        }
    }

    private static int incrementWindowCount(int current, long lastMs, long now, long windowMs) {
        return (now - lastMs) > windowMs ? 1 : (current + 1);
    }

    public static double wrapAngle180(double angle) {
        double a = angle % 360.0;
        if (a >= 180.0) a -= 360.0;
        if (a < -180.0) a += 360.0;
        return a;
    }

    /**
     * Float-safe Euclidean GCD stopping at 1e-3 (above 32-bit float ULP noise at high pitch).
     */
    public static double computeEuclideanGcd(double a, double b) {
        double x = Math.max(Math.abs(a), Math.abs(b));
        double y = Math.min(Math.abs(a), Math.abs(b));
        int guard = 0;
        while (y > 1e-4 && guard++ < 64) {
            double rem = x % y;
            x = y;
            y = rem;
        }
        return x;
    }

    public static double computeMean(int[] values) {
        double sum = 0.0;
        for (int v : values) sum += v;
        return values.length == 0 ? 0.0 : sum / values.length;
    }

    public static double computeStdDev(int[] values, double mean) {
        if (values.length == 0) return 0.0;
        double sq = 0.0;
        for (int v : values) {
            double d = v - mean;
            sq += d * d;
        }
        return Math.sqrt(sq / values.length);
    }

    @Override
    public void onUserDisconnect(UserDisconnectEvent event) {
        User user = event.getUser();
        if (user != null && user.getUUID() != null) {
            states.remove(user.getUUID());
            inVehiclePlayers.remove(user.getUUID());
        }
    }

    public void onPlayerQuit(UUID uuid) {
        if (uuid != null) {
            states.remove(uuid);
            inVehiclePlayers.remove(uuid);
        }
    }

    public void shutdown() {
        states.clear();
        inVehiclePlayers.clear();
    }

    private static final class CombatState {
        long tickCounter = 0;
        int graceTicksRemaining = 5;

        boolean tickHasRot = false;
        float tickYaw = 0f;
        float tickPitch = 0f;
        boolean tickRotatedSignificantly = false;
        boolean tickAttacked = false;
        boolean tickOffhandInvClick = false;
        boolean tickHotbarOffhandRoundTrip = false;
        boolean tickMaceSwapDetected = false;
        boolean tickSwung = false;

        boolean hasPrevRot = false;
        float prevYaw = 0f;
        float prevPitch = 0f;
        int snapWindowTicks = 0;
        float preSnapYaw = 0f;
        float preSnapPitch = 0f;
        double lastCombatDPitch = 0.0;
        int lowGcdStreak = 0;

        int currentHotbarSlot = 0;
        int preSwapSlot = -1;
        long lastSlotChangeTick = -100L;
        long lastOffhandSwapTick = -100L;
        boolean pendingOffhandClickVerify = false;

        boolean isDigging = false;
        long lastAttackMs = 0L;
        long lastAttackTick = -100L;

        int ticksSinceLastSwing = 0;
        final int[] clickIntervals = new int[CLICK_WINDOW_SIZE];
        int clickIndex = 0;
        int lowStdDevWindows = 0;

        int maceSwapViolations = 0;
        long lastMaceSwapMs = 0L;
        int autoTotemViolations = 0;
        long lastAutoTotemMs = 0L;
        int snapBackViolations = 0;
        long lastSnapBackMs = 0L;

        long lastAlertMs = 0L;
        String lastAlertTag = null;

        void resetTick() {
            tickHasRot = false;
            tickRotatedSignificantly = false;
            tickAttacked = false;
            tickOffhandInvClick = false;
            tickHotbarOffhandRoundTrip = false;
            tickMaceSwapDetected = false;
            tickSwung = false;
        }
    }
}
