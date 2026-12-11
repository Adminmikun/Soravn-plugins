package vn.soramc.chatgames.util;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Chuẩn hóa chuỗi tiếng Việt an toàn cho cả Java PC và Bedrock (iOS/Android/macOS).
 * Hỗ trợ đầy đủ NFC (đúng dấu) và NFD + map đ/Đ -> d/D (bỏ dấu).
 */
public final class TextNormalizer {

    private static final Pattern ZERO_WIDTH_PATTERN = Pattern.compile("[\\u200B-\\u200D\\uFEFF\\u00AD]");
    private static final Pattern MULTI_SPACE_PATTERN = Pattern.compile("\\s+");
    private static final Pattern LEADING_WRAP_PUNCT = Pattern.compile("^[(\\[{\"'`]+");
    private static final Pattern TRAILING_MOBILE_PUNCT = Pattern.compile("[.!?,)\\]}\"'`]+$");
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");

    private TextNormalizer() {
    }

    /**
     * Làm sạch cơ bản: bỏ ký tự ẩn zero-width, gom khoảng trắng thừa, cắt ngoặc/dấu câu đầu-cuối, lowercase và NFC.
     */
    public static String normalizeStrict(final String raw) {
        if (raw == null) {
            return "";
        }
        String s = ZERO_WIDTH_PATTERN.matcher(raw).replaceAll("");
        s = MULTI_SPACE_PATTERN.matcher(s.trim()).replaceAll(" ");
        s = LEADING_WRAP_PUNCT.matcher(s).replaceAll("").trim();
        s = TRAILING_MOBILE_PUNCT.matcher(s).replaceAll("").trim();
        s = Normalizer.normalize(s, Normalizer.Form.NFC);
        return s.toLowerCase(Locale.ROOT);
    }

    /**
     * Chuẩn hóa bỏ dấu tiếng Việt: map tường minh đ/Đ -> d/D trước khi tách NFD và xóa dấu tổ hợp.
     */
    public static String normalizeFolded(final String raw) {
        final String strict = normalizeStrict(raw);
        if (strict.isEmpty()) {
            return "";
        }
        final String replacedD = strict.replace('đ', 'd').replace('Đ', 'd');
        final String nfd = Normalizer.normalize(replacedD, Normalizer.Form.NFD);
        return COMBINING_MARKS.matcher(nfd).replaceAll("").toLowerCase(Locale.ROOT);
    }

    /**
     * Chuẩn hóa theo cờ ignoreDiacritics.
     */
    public static String normalize(final String raw, final boolean ignoreDiacritics) {
        return ignoreDiacritics ? normalizeFolded(raw) : normalizeStrict(raw);
    }
}
