package vn.soramc.chatgames.model;

import java.util.Locale;
import java.util.Optional;

public enum GameModeType {
    MULTIPLE_CHOICE("multiple-choice", "Trắc Nghiệm"),
    MATH("math", "Tính Nhẩm Đa Môn"),
    TRIVIA("trivia", "Hỏi Đáp Kiến Thức"),
    FILL_BLANK("fill-blank", "Điền Từ / Tục Ngữ"),
    WORD_MATCH("word-match", "Ghép Từ Tiếng Việt"),
    UNSCRAMBLE("unscramble", "Giải Mã Từ"),
    REACTION("reaction", "Phản Xạ Nhanh");

    private final String id;
    private final String defaultTitle;

    GameModeType(final String id, final String defaultTitle) {
        this.id = id;
        this.defaultTitle = defaultTitle;
    }

    public String id() {
        return this.id;
    }

    public String defaultTitle() {
        return this.defaultTitle;
    }

    public static Optional<GameModeType> parse(final String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        final String key = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        for (final GameModeType type : values()) {
            if (type.id.equals(key) || type.name().equalsIgnoreCase(raw.trim())) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
