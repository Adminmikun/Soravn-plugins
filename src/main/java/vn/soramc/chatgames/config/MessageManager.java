package vn.soramc.chatgames.config;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Quản lý tin nhắn tiếng Việt dùng Adventure MiniMessage native.
 */
public final class MessageManager {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private final Map<String, String> templates;
    private final String prefix;

    public MessageManager(final YamlConfiguration yaml) {
        final Map<String, String> map = new HashMap<>();
        for (final String key : yaml.getKeys(false)) {
            final String val = yaml.getString(key);
            if (val != null) {
                map.put(key, val);
            }
        }
        this.templates = Map.copyOf(map);
        this.prefix = map.getOrDefault("prefix", "<gold><bold>SoraGame</bold></gold> <dark_gray>»</dark_gray> ");
    }

    public Component parse(final String miniMessage) {
        return MM.deserialize(miniMessage == null ? "" : miniMessage);
    }

    /**
     * Escapes các thẻ MiniMessage trong chuỗi đầu vào của người chơi/bên ngoài để chống injection.
     */
    public static String escape(final String untrusted) {
        return MM.escapeTags(untrusted == null ? "" : untrusted);
    }

    public Component get(final String key, final boolean withPrefix, final String... replacements) {
        String raw = this.templates.getOrDefault(key, "<red>Thiếu key tin nhắn: " + escape(key) + "</red>");
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            raw = raw.replace(replacements[i], replacements[i + 1] == null ? "" : replacements[i + 1]);
        }
        if (withPrefix) {
            raw = this.prefix + raw;
        }
        return MM.deserialize(raw.stripTrailing());
    }

    public String raw(final String key, final String fallback) {
        return this.templates.getOrDefault(key, fallback);
    }

    /**
     * Định dạng số tiền nguyên (vd: 50000) để ghép với đơn vị "tiền" trong messages.yml -> "+50000 tiền".
     */
    public static String formatMoney(final double amount) {
        return String.valueOf(Math.round(amount));
    }

    public static String formatSeconds(final long millis) {
        return String.format(Locale.US, "%.2f", millis / 1000.0);
    }
}
