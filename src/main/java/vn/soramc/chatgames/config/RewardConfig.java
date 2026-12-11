package vn.soramc.chatgames.config;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Logger;

/**
 * Cấu hình phần thưởng từ rewards.yml (Money + Item phân tầng Hiếm / Sử Thi / Cực Hiếm + BXH Bảng Trạng Nguyên).
 * Tuyệt đối KHÔNG cấp PlayerPoints.
 */
public final class RewardConfig {

    public record ItemRewardSpec(
            String id,
            int weight,
            Material material,
            int amount,
            String displayName,
            List<String> lore,
            Map<String, Integer> enchantments
    ) {
        public String plainLabel() {
            final String cleanName = (this.displayName == null || this.displayName.isBlank())
                    ? this.material.name()
                    : this.displayName.replaceAll("<[^>]+>", "");
            return this.amount + "x " + cleanName;
        }

        public ItemRewardSpec withAmount(final int newAmount) {
            final int clamped = Math.min(this.material.getMaxStackSize(), Math.max(1, newAmount));
            return new ItemRewardSpec(
                    this.id, this.weight, this.material, clamped,
                    this.displayName, this.lore, this.enchantments
            );
        }

        public String serializeEnchantments() {
            if (this.enchantments == null || this.enchantments.isEmpty()) {
                return "";
            }
            final StringBuilder sb = new StringBuilder();
            for (final Map.Entry<String, Integer> entry : this.enchantments.entrySet()) {
                if (!sb.isEmpty()) {
                    sb.append(';');
                }
                sb.append(entry.getKey()).append(':').append(entry.getValue());
            }
            return sb.toString();
        }

        public static Map<String, Integer> deserializeEnchantments(final String raw) {
            if (raw == null || raw.isBlank()) {
                return Map.of();
            }
            final Map<String, Integer> map = new LinkedHashMap<>();
            for (final String token : raw.split(";")) {
                final String trimmed = token.trim();
                if (trimmed.isEmpty()) continue;
                final int idx = trimmed.lastIndexOf(':');
                if (idx <= 0 || idx >= trimmed.length() - 1) continue;
                final String key = trimmed.substring(0, idx).trim().toLowerCase(Locale.ROOT);
                try {
                    final int level = Math.max(1, Integer.parseInt(trimmed.substring(idx + 1).trim()));
                    map.put(key, level);
                } catch (final NumberFormatException ignored) {
                }
            }
            return Collections.unmodifiableMap(map);
        }
    }

    public record ItemPool(List<ItemRewardSpec> items, int totalWeight) {
        public boolean isEmpty() {
            return this.items.isEmpty() || this.totalWeight <= 0;
        }
    }

    public record WeeklyRankReward(int rank, double money, ItemRewardSpec item) {
    }

    private final Map<String, ItemPool> itemPools;
    private final ItemRewardSpec fallbackItem;
    private final Map<Integer, WeeklyRankReward> weeklyRewards;

    public RewardConfig(final YamlConfiguration yaml, final Logger logger) {
        final Map<String, ItemPool> pools = new HashMap<>();

        // Đọc các kho vật phẩm theo độ hiếm: rare, epic, mythic (hoặc bất kỳ tên pool nào admin tự thêm)
        final ConfigurationSection poolsSec = yaml.getConfigurationSection("item-pools");
        if (poolsSec != null) {
            for (final String poolName : poolsSec.getKeys(false)) {
                final ConfigurationSection poolSub = poolsSec.getConfigurationSection(poolName);
                if (poolSub == null) continue;
                final ItemPool pool = parsePool(poolSub, logger);
                if (!pool.isEmpty()) {
                    pools.put(poolName.toLowerCase(Locale.ROOT), pool);
                }
            }
        }

        // Tương thích ngược nếu file rewards.yml cũ dùng mục item-rewards
        final ConfigurationSection legacyItemSec = yaml.getConfigurationSection("item-rewards");
        if (legacyItemSec != null && !pools.containsKey("rare")) {
            final ItemPool legacyPool = parsePool(legacyItemSec, logger);
            if (!legacyPool.isEmpty()) {
                pools.put("rare", legacyPool);
            }
        }

        if (pools.isEmpty()) {
            final ItemRewardSpec def = new ItemRewardSpec(
                    "default_apple", 10, Material.GOLDEN_APPLE, 3,
                    "<gold>Táo Vàng</gold>", List.of(), Map.of()
            );
            pools.put("rare", new ItemPool(List.of(def), 10));
        }
        this.itemPools = Map.copyOf(pools);

        final ConfigurationSection fbSec = yaml.getConfigurationSection("fallback-item-reward");
        ItemRewardSpec fb = fbSec != null ? parseItemSpec("fallback", fbSec, logger) : null;
        if (fb == null) {
            final ItemPool firstPool = this.itemPools.values().iterator().next();
            fb = firstPool.items().get(0);
        }
        this.fallbackItem = fb;

        final Map<Integer, WeeklyRankReward> weekly = new HashMap<>();
        final ConfigurationSection weeklySec = yaml.getConfigurationSection("weekly-top-rewards");
        if (weeklySec != null) {
            for (final String rankKey : weeklySec.getKeys(false)) {
                try {
                    final int rank = Integer.parseInt(rankKey.trim());
                    final ConfigurationSection rankSec = weeklySec.getConfigurationSection(rankKey);
                    if (rankSec == null) continue;
                    final double money = Math.max(0.0, rankSec.getDouble("money", 0.0));
                    final ConfigurationSection rankItemSec = rankSec.getConfigurationSection("item");
                    final ItemRewardSpec rankItem = rankItemSec != null
                            ? parseItemSpec("weekly_" + rank, rankItemSec, logger)
                            : null;
                    weekly.put(rank, new WeeklyRankReward(rank, money, rankItem));
                } catch (final NumberFormatException ignored) {
                    logger.warning("Bỏ qua khóa hạng tuần không hợp lệ trong rewards.yml: " + rankKey);
                }
            }
        }
        this.weeklyRewards = Map.copyOf(weekly);
    }

    private static ItemPool parsePool(final ConfigurationSection sec, final Logger logger) {
        final List<ItemRewardSpec> list = new ArrayList<>();
        int weightSum = 0;
        for (final String key : sec.getKeys(false)) {
            final ConfigurationSection sub = sec.getConfigurationSection(key);
            if (sub == null) continue;
            final ItemRewardSpec spec = parseItemSpec(key, sub, logger);
            if (spec != null && spec.weight() > 0) {
                list.add(spec);
                weightSum += spec.weight();
            }
        }
        return new ItemPool(List.copyOf(list), weightSum);
    }

    private static ItemRewardSpec parseItemSpec(final String id, final ConfigurationSection sec, final Logger logger) {
        final String matName = sec.getString("material", "GOLDEN_APPLE").trim().toUpperCase(Locale.ROOT);
        final Material mat = Material.matchMaterial(matName);
        if (mat == null || mat.isAir()) {
            logger.warning("Vật phẩm không hợp lệ trong rewards.yml (" + id + "): " + matName);
            return null;
        }
        final int weight = Math.max(1, sec.getInt("weight", 10));
        final int amount = Math.min(mat.getMaxStackSize(), Math.max(1, sec.getInt("amount", 1)));
        final String displayName = sec.getString("display-name", "");
        final List<String> lore = List.copyOf(sec.getStringList("lore"));

        final Map<String, Integer> enchants = new LinkedHashMap<>();
        final ConfigurationSection enchSec = sec.getConfigurationSection("enchantments");
        if (enchSec != null) {
            for (final String enchKey : enchSec.getKeys(false)) {
                final int level = Math.max(1, enchSec.getInt(enchKey, 1));
                enchants.put(enchKey.trim().toLowerCase(Locale.ROOT), level);
            }
        }

        return new ItemRewardSpec(id, weight, mat, amount, displayName, lore, Collections.unmodifiableMap(enchants));
    }

    public ItemRewardSpec rollFromPool(final String poolName) {
        if (poolName == null || poolName.isBlank()) {
            return null;
        }
        ItemPool pool = this.itemPools.get(poolName.trim().toLowerCase(Locale.ROOT));
        if (pool == null || pool.isEmpty()) {
            pool = this.itemPools.get("rare");
        }
        if (pool == null || pool.isEmpty()) {
            return this.fallbackItem;
        }
        return rollWeighted(pool.items(), pool.totalWeight());
    }

    public boolean hasPool(final String poolName) {
        if (poolName == null || poolName.isBlank()) return false;
        final ItemPool pool = this.itemPools.get(poolName.trim().toLowerCase(Locale.ROOT));
        return pool != null && !pool.isEmpty();
    }

    private static ItemRewardSpec rollWeighted(final List<ItemRewardSpec> pool, final int total) {
        int r = ThreadLocalRandom.current().nextInt(total);
        for (final ItemRewardSpec spec : pool) {
            r -= spec.weight();
            if (r < 0) {
                return spec;
            }
        }
        return pool.get(0);
    }

    public ItemRewardSpec fallbackItem() {
        return this.fallbackItem;
    }

    public Map<Integer, WeeklyRankReward> weeklyRewards() {
        return this.weeklyRewards;
    }
}
