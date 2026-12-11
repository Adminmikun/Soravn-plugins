package vn.soramc.chatgames.reward;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.IllegalPluginAccessException;
import vn.soramc.chatgames.SoraChatGamesPlugin;
import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.config.RewardConfig;
import vn.soramc.chatgames.model.PendingReward;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Xử lý trao thưởng Money (Vault) & Item hiếm -> cực hiếm (hỗ trợ EnchantmentStorageMeta cho ENCHANTED_BOOK)
 * và pipeline /cg claim chống dupe & chống mất quà 100%.
 */
public final class RewardService {

    private final SoraChatGamesPlugin plugin;
    private final Set<UUID> claimingLocks = ConcurrentHashMap.newKeySet();
    private final Set<Long> pendingDeliveryIds = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    public RewardService(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
    }

    public void shutdown() {
        this.shuttingDown.set(true);
        if (!this.pendingDeliveryIds.isEmpty()) {
            final List<Long> stranded = new ArrayList<>(this.pendingDeliveryIds);
            this.pendingDeliveryIds.removeAll(stranded);
            this.plugin.database().rollbackPendingClaimSync(stranded);
        }
    }

    public boolean depositMoneyMainThread(final UUID uuid, final double amount) {
        return this.plugin.depositEconomy(uuid, amount);
    }

    public void giveItemOrStoreMainThread(final UUID uuid, final RewardConfig.ItemRewardSpec spec, final String reason) {
        final Player online = Bukkit.getPlayer(uuid);
        if (online == null || !online.isOnline() || countFreeInventorySlots(online) < 1) {
            this.plugin.database().addPendingItemAsync(uuid, spec, reason);
            if (online != null && online.isOnline()) {
                online.sendMessage(this.plugin.messages().get(
                        "inventory-full-stored", true, "{item}", MessageManager.escape(spec.plainLabel())));
            }
            return;
        }
        final ItemStack item = buildItemStack(spec);
        final var leftover = online.getInventory().addItem(item);
        if (!leftover.isEmpty()) {
            final int leftoverAmt = leftover.values().stream().mapToInt(ItemStack::getAmount).sum();
            if (leftoverAmt > 0) {
                final RewardConfig.ItemRewardSpec remainderSpec = spec.withAmount(leftoverAmt);
                this.plugin.database().addPendingItemAsync(uuid, remainderSpec, reason);
                online.sendMessage(this.plugin.messages().get(
                        "inventory-full-stored", true, "{item}", MessageManager.escape(remainderSpec.plainLabel())));
            }
        }
    }

    public void executeClaim(final Player player) {
        if (this.shuttingDown.get()) {
            return;
        }
        final UUID uuid = player.getUniqueId();
        if (!this.claimingLocks.add(uuid)) {
            player.sendMessage(this.plugin.messages().get("claim-in-progress", true));
            return;
        }

        final int freeSlots = countFreeInventorySlots(player);
        this.plugin.database().claimPendingAtomicAsync(uuid, freeSlots)
                .thenCompose(claimedList -> {
                    final List<Long> claimedIds = claimedList.stream().map(PendingReward::id).toList();
                    if (!claimedIds.isEmpty()) {
                        this.pendingDeliveryIds.addAll(claimedIds);
                    }
                    if (this.shuttingDown.get() && !claimedIds.isEmpty()) {
                        this.pendingDeliveryIds.removeAll(claimedIds);
                        this.plugin.database().rollbackPendingClaimSync(claimedIds);
                        return CompletableFuture.completedFuture(null);
                    }

                    final CompletableFuture<Void> mainFuture = new CompletableFuture<>();
                    try {
                        Bukkit.getScheduler().runTask(this.plugin, () -> {
                            try {
                                if (claimedList.isEmpty()) {
                                    this.plugin.database().countPendingRewardsAsync(uuid).thenAccept(totalPending ->
                                            this.plugin.runSyncSafely(() -> {
                                                final Player p = Bukkit.getPlayer(uuid);
                                                if (p == null || !p.isOnline()) return;
                                                if (totalPending > 0 && freeSlots <= 0) {
                                                    p.sendMessage(this.plugin.messages().get("claim-need-space", true));
                                                } else {
                                                    p.sendMessage(this.plugin.messages().get("claim-empty", true));
                                                }
                                            }));
                                    mainFuture.complete(null);
                                    return;
                                }

                                final Player current = Bukkit.getPlayer(uuid);
                                final List<Long> rollbackIds = new ArrayList<>();
                                final List<Component> deliveredLines = new ArrayList<>();
                                final List<CompletableFuture<Void>> followUps = new ArrayList<>();
                                final MessageManager mm = this.plugin.messages();
                                int deliveredCount = 0;
                                boolean itemRollback = false;
                                boolean moneyRollback = false;

                                for (final PendingReward reward : claimedList) {
                                    if (!this.pendingDeliveryIds.remove(reward.id())) {
                                        continue;
                                    }

                                    if ("MONEY".equalsIgnoreCase(reward.rewardType())) {
                                        if (depositMoneyMainThread(uuid, reward.moneyAmount())) {
                                            deliveredCount++;
                                            deliveredLines.add(mm.get(
                                                    "claim-money-line",
                                                    false,
                                                    "{money}", MessageManager.formatMoney(reward.moneyAmount())
                                            ));
                                        } else {
                                            rollbackIds.add(reward.id());
                                            moneyRollback = true;
                                        }
                                    } else if ("ITEM".equalsIgnoreCase(reward.rewardType())) {
                                        if (current == null || !current.isOnline() || countFreeInventorySlots(current) < 1) {
                                            rollbackIds.add(reward.id());
                                            itemRollback = true;
                                            continue;
                                        }
                                        final ItemStack stack = buildItemStackFromPending(reward);
                                        if (stack == null) {
                                            rollbackIds.add(reward.id());
                                            itemRollback = true;
                                            continue;
                                        }
                                        final int requestedAmt = stack.getAmount();
                                        final var leftover = current.getInventory().addItem(stack);
                                        if (leftover.isEmpty()) {
                                            deliveredCount++;
                                            deliveredLines.add(mm.get(
                                                    "claim-item-line",
                                                    false,
                                                    "{item}", formatPendingItemLabel(reward, requestedAmt)
                                            ));
                                        } else {
                                            final int leftoverAmt = leftover.values().stream()
                                                    .mapToInt(ItemStack::getAmount).sum();
                                            if (leftoverAmt >= requestedAmt) {
                                                rollbackIds.add(reward.id());
                                                itemRollback = true;
                                            } else if (leftoverAmt > 0) {
                                                deliveredCount++;
                                                deliveredLines.add(mm.get(
                                                        "claim-item-line",
                                                        false,
                                                        "{item}", formatPendingItemLabel(reward, requestedAmt - leftoverAmt)
                                                ));
                                                followUps.add(this.plugin.database()
                                                        .addPendingItemPartialAsync(uuid, reward, leftoverAmt));
                                            } else {
                                                deliveredCount++;
                                                deliveredLines.add(mm.get(
                                                        "claim-item-line",
                                                        false,
                                                        "{item}", formatPendingItemLabel(reward, requestedAmt)
                                                ));
                                            }
                                        }
                                    }
                                }

                                if (current != null && current.isOnline()) {
                                    if (deliveredCount > 0) {
                                        current.sendMessage(mm.get(
                                                "claim-success", true, "{count}", String.valueOf(deliveredCount)));
                                        for (final Component line : deliveredLines) {
                                            current.sendMessage(Component.text(" - ").append(line));
                                        }
                                    } else if (itemRollback) {
                                        current.sendMessage(mm.get("claim-need-space", true));
                                    } else if (moneyRollback) {
                                        current.sendMessage(mm.parse(
                                                "<red>Hệ thống kinh tế (Vault) tạm thời chưa sẵn sàng, thưởng tiền vẫn được giữ an toàn trong /cg claim.</red>"));
                                    }
                                }

                                if (!rollbackIds.isEmpty()) {
                                    followUps.add(this.plugin.database().rollbackPendingClaimAsync(rollbackIds));
                                }

                                if (followUps.isEmpty()) {
                                    mainFuture.complete(null);
                                } else {
                                    CompletableFuture.allOf(followUps.toArray(new CompletableFuture[0]))
                                            .whenComplete((v, err) -> mainFuture.complete(null));
                                }
                            } catch (final Throwable t) {
                                mainFuture.completeExceptionally(t);
                            }
                        });
                    } catch (final IllegalPluginAccessException shutdownEx) {
                        if (!claimedIds.isEmpty()) {
                            this.pendingDeliveryIds.removeAll(claimedIds);
                            this.plugin.database().rollbackPendingClaimSync(claimedIds);
                        }
                        return CompletableFuture.completedFuture(null);
                    }
                    return mainFuture;
                })
                .whenComplete((v, err) -> this.claimingLocks.remove(uuid));
    }

    public ItemStack buildItemStack(final RewardConfig.ItemRewardSpec spec) {
        final ItemStack stack = new ItemStack(spec.material(), spec.amount());
        final ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            final MessageManager mm = this.plugin.messages();
            if (spec.displayName() != null && !spec.displayName().isBlank()) {
                meta.displayName(mm.parse(spec.displayName()).decoration(TextDecoration.ITALIC, false));
            }
            if (!spec.lore().isEmpty()) {
                final List<Component> loreComponents = spec.lore().stream()
                        .map(line -> mm.parse(line).decoration(TextDecoration.ITALIC, false))
                        .toList();
                meta.lore(loreComponents);
            }
            if (spec.enchantments() != null && !spec.enchantments().isEmpty()) {
                for (final Map.Entry<String, Integer> entry : spec.enchantments().entrySet()) {
                    final Enchantment ench = resolveEnchantment(entry.getKey());
                    if (ench == null) {
                        this.plugin.getLogger().warning("Không tìm thấy phù phép trong rewards.yml: " + entry.getKey());
                        continue;
                    }
                    final int lvl = Math.max(1, entry.getValue());
                    if (meta instanceof EnchantmentStorageMeta bookMeta) {
                        bookMeta.addStoredEnchant(ench, lvl, true);
                    } else {
                        meta.addEnchant(ench, lvl, true);
                    }
                }
            }
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private static Enchantment resolveEnchantment(final String rawKey) {
        if (rawKey == null || rawKey.isBlank()) return null;
        try {
            final String clean = rawKey.trim().toLowerCase(Locale.ROOT);
            final NamespacedKey key = clean.contains(":")
                    ? NamespacedKey.fromString(clean)
                    : NamespacedKey.minecraft(clean);
            if (key == null) return null;
            return RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(key);
        } catch (final Exception ignored) {
            return null;
        }
    }

    private ItemStack buildItemStackFromPending(final PendingReward reward) {
        if (reward.itemMaterial() == null) return null;
        final Material mat = Material.matchMaterial(reward.itemMaterial());
        if (mat == null || mat.isAir()) return null;
        final int amount = Math.min(mat.getMaxStackSize(), Math.max(1, reward.itemAmount()));
        final List<String> lore = (reward.itemLoreJoined() == null || reward.itemLoreJoined().isBlank())
                ? List.of()
                : List.of(reward.itemLoreJoined().split("\n"));
        final Map<String, Integer> enchants = RewardConfig.ItemRewardSpec.deserializeEnchantments(reward.itemEnchants());
        final RewardConfig.ItemRewardSpec spec = new RewardConfig.ItemRewardSpec(
                "pending_" + reward.id(), 1, mat, amount, reward.itemDisplayName(), lore, enchants);
        return buildItemStack(spec);
    }

    private static String formatPendingItemLabel(final PendingReward reward, final int amount) {
        final String raw = (reward.itemDisplayName() != null && !reward.itemDisplayName().isBlank())
                ? reward.itemDisplayName().replaceAll("<[^>]+>", "")
                : (reward.itemMaterial() != null ? reward.itemMaterial() : "Vật phẩm");
        return amount + "x " + MessageManager.escape(raw);
    }

    public static int countFreeInventorySlots(final Player player) {
        int free = 0;
        for (final ItemStack item : player.getInventory().getStorageContents()) {
            if (item == null || item.getType().isAir()) {
                free++;
            }
        }
        return free;
    }
}
