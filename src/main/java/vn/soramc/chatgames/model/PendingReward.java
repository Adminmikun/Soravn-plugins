package vn.soramc.chatgames.model;

import java.util.UUID;

/**
 * Phần thưởng đang chờ nhận qua /cg claim (gồm Money hoặc Item kèm phù phép, hoàn toàn không dùng PlayerPoints).
 */
public record PendingReward(
        long id,
        UUID uuid,
        String rewardType, // "MONEY" hoặc "ITEM"
        double moneyAmount,
        String itemMaterial,
        int itemAmount,
        String itemDisplayName,
        String itemLoreJoined,
        String itemEnchants, // dạng "mending:1;unbreaking:3" hoặc ""
        String reason
) {
}
