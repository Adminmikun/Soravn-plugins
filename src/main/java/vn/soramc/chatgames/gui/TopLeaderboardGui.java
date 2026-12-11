package vn.soramc.chatgames.gui;

import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import vn.soramc.chatgames.SoraChatGamesPlugin;
import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.model.PlayerStats;
import vn.soramc.chatgames.storage.DatabaseManager;

import java.util.List;

/**
 * Bảng Trạng Nguyên SoraMC dạng Chest GUI 3 hàng đối xứng 5x2 thống nhất Java & Bedrock (Geyser).
 * Hỗ trợ chuyển nhanh giữa Bảng Trạng Nguyên Tuần và Bảng Trạng Nguyên Tổng, chạm 1 lần để Nhận quà (/cg claim) hoặc Bật/Tắt minigame.
 */
public final class TopLeaderboardGui implements Listener {

    private static final class TopHolder implements InventoryHolder {
        private Inventory inventory;
        private boolean allTimeMode;

        private TopHolder(final boolean allTimeMode) {
            this.allTimeMode = allTimeMode;
        }

        @Override
        public Inventory getInventory() {
            return this.inventory;
        }
    }

    private static final int SLOT_CLAIM = 2;
    private static final int SLOT_SELF_STATS = 4;
    private static final int SLOT_MODE_SWITCH = 5;
    private static final int SLOT_TOGGLE = 6;
    private static final int[] TOP_SLOTS = {11, 12, 13, 14, 15, 20, 21, 22, 23, 24};

    private final SoraChatGamesPlugin plugin;

    public TopLeaderboardGui(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
    }

    public void open(final Player player) {
        open(player, false);
    }

    public void open(final Player player, final boolean allTimeMode) {
        final MessageManager mm = this.plugin.messages();
        final TopHolder holder = new TopHolder(allTimeMode);
        final String guiTitle = allTimeMode
                ? "<gold><bold>Bảng Trạng Nguyên (Tổng)</bold></gold>"
                : "<gold><bold>Bảng Trạng Nguyên (Tuần)</bold></gold>";
        final Inventory inv = Bukkit.createInventory(holder, 27, mm.parse(guiTitle));
        holder.inventory = inv;

        populateInventory(inv, player, allTimeMode);
        player.openInventory(inv);
    }

    private void populateInventory(final Inventory inv, final Player player, final boolean allTimeMode) {
        final ItemStack filler = createIcon(Material.GRAY_STAINED_GLASS_PANE, " ", List.of());
        for (int i = 0; i < inv.getSize(); i++) {
            inv.setItem(i, filler);
        }

        final DatabaseManager db = this.plugin.database();
        final PlayerStats self = db.getOnlineStats(player.getUniqueId(), player.getName());
        final String selfBest = self.bestTimeMs() > 0L ? MessageManager.formatSeconds(self.bestTimeMs()) + "s" : "--";
        final int selfRank = db.findRankInCached(allTimeMode ? db.cachedTopAllTime() : db.cachedTopWeekly(), player.getUniqueId());
        final String selfTitle = DatabaseManager.scholarColoredTitleForRank(selfRank);

        inv.setItem(SLOT_CLAIM, createIcon(
                Material.CHEST,
                "<green><bold>Nhận thưởng (/cg claim)</bold></green>",
                List.of(
                        "<gray>Chạm để nhận ngay thưởng tiền</gray>",
                        "<gray>và vật phẩm hiếm đang chờ nhận.</gray>"
                )
        ));

        inv.setItem(SLOT_SELF_STATS, createIcon(
                Material.BOOK,
                "<aqua><bold>Thành tích của bạn</bold></aqua>",
                List.of(
                        "<gray>Danh hiệu:</gray> " + selfTitle,
                        "<gray>Tuần này:</gray> <green>" + self.weeklyWins() + "</green> <dark_gray>|</dark_gray> <gray>Tổng:</gray> <yellow>" + self.totalWins() + "</yellow>",
                        "<gray>Kỷ lục:</gray> <white>" + selfBest + "</white>",
                        "<gray>Top 1-3 tuần nhận tiền + quà cực hiếm!</gray>"
                )
        ));

        inv.setItem(SLOT_MODE_SWITCH, createIcon(
                allTimeMode ? Material.CLOCK : Material.COMPASS,
                allTimeMode ? "<yellow><bold>Đang xem: Tổng (All-Time)</bold></yellow>" : "<gold><bold>Đang xem: Tuần (Weekly)</bold></gold>",
                List.of(
                        "<gray>Chạm để đổi sang bảng</gray>",
                        allTimeMode ? "<green>Bảng Trạng Nguyên Tuần</green>" : "<aqua>Bảng Trạng Nguyên Tổng</aqua>"
                )
        ));

        inv.setItem(SLOT_TOGGLE, buildToggleIcon(self.isOptOut()));

        final List<DatabaseManager.LeaderboardEntry> top = allTimeMode ? db.cachedTopAllTime() : db.cachedTopWeekly();
        for (int i = 0; i < TOP_SLOTS.length; i++) {
            final int rank = i + 1;
            final String rankTitle = DatabaseManager.scholarColoredTitleForRank(rank);
            if (i < top.size()) {
                final DatabaseManager.LeaderboardEntry entry = top.get(i);
                final Material mat = switch (rank) {
                    case 1 -> Material.NETHER_STAR;
                    case 2 -> Material.GOLD_INGOT;
                    case 3 -> Material.DIAMOND;
                    default -> Material.PAPER;
                };
                final String bestStr = entry.bestTimeMs() > 0L
                        ? MessageManager.formatSeconds(entry.bestTimeMs()) + "s"
                        : "--";
                inv.setItem(TOP_SLOTS[i], createIcon(
                        mat,
                        "<gold>#" + rank + "</gold> " + rankTitle + " <yellow>" + MessageManager.escape(entry.name()) + "</yellow>",
                        List.of(
                                "<gray>Thắng tuần:</gray> <green>" + entry.weeklyWins() + "</green>",
                                "<gray>Tổng thắng:</gray> <aqua>" + entry.totalWins() + "</aqua>",
                                "<gray>Nhanh nhất:</gray> <white>" + bestStr + "</white>"
                        )
                ));
            } else {
                inv.setItem(TOP_SLOTS[i], createIcon(
                        Material.LIGHT_GRAY_STAINED_GLASS_PANE,
                        "<gray>#" + rank + "</gray> " + rankTitle + " <dark_gray>(Trống)</dark_gray>",
                        List.of("<dark_gray>Hãy chat đúng để ghi danh Bảng Vàng!</dark_gray>")
                ));
            }
        }
    }

    private ItemStack buildToggleIcon(final boolean optedOut) {
        return createIcon(
                optedOut ? Material.GRAY_DYE : Material.LIME_DYE,
                optedOut ? "<red><bold>Minigame: Đang TẮT</bold></red>" : "<green><bold>Minigame: Đang BẬT</bold></green>",
                List.of("<gray>Chạm để bật/tắt thông báo ChatGames.</gray>")
        );
    }

    private ItemStack createIcon(final Material material, final String title, final List<String> loreLines) {
        final ItemStack stack = new ItemStack(material);
        final ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            final MessageManager mm = this.plugin.messages();
            meta.displayName(mm.parse(title).decoration(TextDecoration.ITALIC, false));
            if (!loreLines.isEmpty()) {
                meta.lore(loreLines.stream()
                        .map(line -> mm.parse(line).decoration(TextDecoration.ITALIC, false))
                        .toList());
            }
            stack.setItemMeta(meta);
        }
        return stack;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(final InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof TopHolder holder)) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        final int rawSlot = event.getRawSlot();
        if (rawSlot == SLOT_CLAIM) {
            this.plugin.runSyncSafely(() -> {
                if (!player.isOnline()) return;
                player.closeInventory();
                if (player.hasPermission("sorachatgames.claim")) {
                    this.plugin.rewards().executeClaim(player);
                } else {
                    player.sendMessage(this.plugin.messages().get("no-permission", true));
                }
            });
        } else if (rawSlot == SLOT_MODE_SWITCH) {
            final boolean nextMode = !holder.allTimeMode;
            this.plugin.runSyncSafely(() -> {
                if (!player.isOnline()) return;
                open(player, nextMode);
            });
        } else if (rawSlot == SLOT_TOGGLE) {
            if (player.hasPermission("sorachatgames.toggle")) {
                final boolean nowOptOut = this.plugin.database().toggleOptOut(player.getUniqueId(), player.getName());
                player.sendMessage(this.plugin.messages().get(nowOptOut ? "toggle-off" : "toggle-on", true));
                event.getView().getTopInventory().setItem(SLOT_TOGGLE, buildToggleIcon(nowOptOut));
            } else {
                player.sendMessage(this.plugin.messages().get("no-permission", true));
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(final InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof TopHolder) {
            event.setCancelled(true);
        }
    }
}
