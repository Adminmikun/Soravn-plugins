package vn.soramc.chatgames.game;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.model.GameModeType;
import vn.soramc.chatgames.model.QuestionEntry;
import vn.soramc.chatgames.util.ShuffleBag;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Logger;

/**
 * Ngân hàng câu hỏi tổng hợp cho toàn bộ 7 chế độ chơi của SoraChatGames.
 */
public final class GameQuestionBank {

    // Tách riêng chữ thường và số (bỏ ký tự dễ nhầm l/1/0/o/i) để gõ trên điện thoại chỉ cần chuyển bàn phím 1 lần
    private static final String REACTION_LETTERS = "abcdefghjkmnpqrstuvwxyz";
    private static final String REACTION_DIGITS = "23456789";

    private final DynamicSubjectGenerator dynamicGenerator = new DynamicSubjectGenerator();
    private final DictionaryManager dictionaryManager = new DictionaryManager();

    private ShuffleBag<QuestionEntry> mcBag;
    private ShuffleBag<QuestionEntry> triviaBag;
    private ShuffleBag<FillBlankSpec> fillBag;
    private ShuffleBag<String> unscrambleBag;

    private record FillBlankSpec(
            String category,
            String prompt,
            String scramblePhrase,
            List<String> answers,
            boolean ignoreDiacritics
    ) {
    }

    /**
     * Nạp và kiểm duyệt cú pháp YAML nghiêm ngặt cho tất cả file câu hỏi.
     * Ném ngoại lệ nếu có bất kỳ file YAML nào bị lỗi cú pháp để /cg reload không xóa trắng kho câu hỏi.
     */
    public void loadAllStrict(final File dataFolder, final Logger logger) throws IOException, InvalidConfigurationException {
        final File gamesDir = new File(dataFolder, "games");
        final File dictDir = new File(dataFolder, "dictionary");

        this.dictionaryManager.load(dictDir, logger);
        this.mcBag = loadMultipleChoice(new File(gamesDir, "multiple-choice.yml"), logger);
        this.triviaBag = loadTrivia(new File(gamesDir, "trivia.yml"), logger);
        this.fillBag = loadFillBlank(new File(gamesDir, "fill-blank.yml"), logger);
        this.unscrambleBag = loadUnscramble(new File(gamesDir, "unscramble.yml"), logger);
    }

    public DictionaryManager dictionaryManager() {
        return this.dictionaryManager;
    }

    public boolean isModeReady(final GameModeType mode) {
        return switch (mode) {
            case MULTIPLE_CHOICE -> this.mcBag != null;
            case MATH -> true;
            case TRIVIA -> this.triviaBag != null;
            case FILL_BLANK -> this.fillBag != null;
            case WORD_MATCH -> this.dictionaryManager.hasPrompts();
            case UNSCRAMBLE -> this.unscrambleBag != null;
            case REACTION -> true;
        };
    }

    public QuestionEntry nextQuestion(final GameModeType mode) {
        return switch (mode) {
            case MULTIPLE_CHOICE -> this.mcBag != null ? this.mcBag.next() : this.dynamicGenerator.generateRandom();
            case MATH -> this.dynamicGenerator.generateRandom();
            case TRIVIA -> this.triviaBag != null ? this.triviaBag.next() : this.dynamicGenerator.generateRandom();
            case FILL_BLANK -> buildFillBlankQuestion();
            case WORD_MATCH -> this.dictionaryManager.nextWordMatchQuestion();
            case UNSCRAMBLE -> buildUnscrambleQuestion();
            case REACTION -> buildReactionQuestion();
        };
    }

    private QuestionEntry buildFillBlankQuestion() {
        if (this.fillBag == null) {
            return this.dynamicGenerator.generateRandom();
        }
        final FillBlankSpec spec = this.fillBag.next();
        final String safeCat = MessageManager.escape(spec.category());
        final String prompt;
        if (spec.scramblePhrase() != null && !spec.scramblePhrase().isBlank()) {
            final String scrambled = MessageManager.escape(scrambleWords(spec.scramblePhrase()));
            prompt = "<gray>[" + safeCat + "]</gray> <yellow>Sắp xếp lại cụm từ: <white><bold>"
                    + scrambled + "</bold></white></yellow>";
        } else {
            prompt = "<gray>[" + safeCat + "]</gray> <yellow>" + MessageManager.escape(spec.prompt()) + "</yellow>";
        }
        return new QuestionEntry(
                GameModeType.FILL_BLANK,
                spec.category(),
                prompt,
                spec.answers().get(0),
                spec.answers(),
                spec.ignoreDiacritics(),
                null,
                false
        );
    }

    private QuestionEntry buildUnscrambleQuestion() {
        if (this.unscrambleBag == null) {
            return this.dynamicGenerator.generateRandom();
        }
        final String word = this.unscrambleBag.next();
        final String scrambled = MessageManager.escape(scrambleCharactersGuaranteed(word));
        final String hint = buildWordHint(word);
        return new QuestionEntry(
                GameModeType.UNSCRAMBLE,
                "Giải mã",
                "<yellow>Sắp xếp lại từ: <white><bold>" + scrambled + "</bold></white></yellow>",
                word,
                List.of(word),
                true,
                hint,
                false
        );
    }

    private QuestionEntry buildReactionQuestion() {
        final ThreadLocalRandom rng = ThreadLocalRandom.current();
        // Gom nhóm 3 chữ cái thường + 2 chữ số (vd: sor26) để người chơi Mobile chỉ cần chuyển bàn phím 1 lần
        final StringBuilder sb = new StringBuilder(5);
        for (int i = 0; i < 3; i++) {
            sb.append(REACTION_LETTERS.charAt(rng.nextInt(REACTION_LETTERS.length())));
        }
        for (int i = 0; i < 2; i++) {
            sb.append(REACTION_DIGITS.charAt(rng.nextInt(REACTION_DIGITS.length())));
        }
        final String code = sb.toString();
        return new QuestionEntry(
                GameModeType.REACTION,
                "Phản xạ",
                "<yellow>Gõ nhanh mã sau: <white><bold>" + code + "</bold></white></yellow>",
                code,
                List.of(code),
                true,
                null,
                false
        );
    }

    /**
     * Xáo trộn ký tự đảm bảo KHÔNG bao giờ trùng với từ gốc (vá lỗi của ChatGames gốc).
     */
    public static String scrambleCharactersGuaranteed(final String word) {
        if (word == null || word.length() <= 1) {
            return word == null ? "" : word;
        }
        final List<Character> chars = new ArrayList<>(word.length());
        for (final char c : word.toCharArray()) {
            chars.add(c);
        }
        String result = word;
        for (int attempt = 0; attempt < 12; attempt++) {
            Collections.shuffle(chars, ThreadLocalRandom.current());
            final StringBuilder sb = new StringBuilder(chars.size());
            for (final char c : chars) sb.append(c);
            result = sb.toString();
            if (!result.equalsIgnoreCase(word)) {
                return result;
            }
        }
        return new StringBuilder(word).reverse().toString();
    }

    /**
     * Đảo thứ tự theo từng tiếng (an toàn cho tiếng Việt có dấu trên điện thoại).
     */
    public static String scrambleWords(final String phrase) {
        final List<String> tokens = new ArrayList<>(Arrays.asList(phrase.trim().split("\\s+")));
        if (tokens.size() <= 1) {
            return phrase;
        }
        for (int attempt = 0; attempt < 10; attempt++) {
            Collections.shuffle(tokens, ThreadLocalRandom.current());
            final String candidate = String.join(" / ", tokens);
            if (!String.join(" ", tokens).equalsIgnoreCase(phrase.trim())) {
                return candidate;
            }
        }
        Collections.reverse(tokens);
        return String.join(" / ", tokens);
    }

    private static String buildWordHint(final String word) {
        if (word.length() <= 2) {
            return word.charAt(0) + "_";
        }
        final StringBuilder sb = new StringBuilder();
        sb.append(word.charAt(0));
        for (int i = 1; i < word.length() - 1; i++) {
            sb.append(" _");
        }
        sb.append(' ').append(word.charAt(word.length() - 1));
        return sb.toString();
    }

    private static YamlConfiguration loadStrictYaml(final File file) throws IOException, InvalidConfigurationException {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file);
        return yaml;
    }

    private static ShuffleBag<QuestionEntry> loadMultipleChoice(final File file, final Logger logger)
            throws IOException, InvalidConfigurationException {
        if (!file.exists()) return null;
        final YamlConfiguration yaml = loadStrictYaml(file);
        final ConfigurationSection sec = yaml.getConfigurationSection("questions");
        if (sec == null) return null;

        final List<QuestionEntry> list = new ArrayList<>();
        for (final String key : sec.getKeys(false)) {
            final ConfigurationSection q = sec.getConfigurationSection(key);
            if (q == null) continue;
            final String category = q.getString("category", "Trắc nghiệm");
            final String question = q.getString("question", "").trim();
            final List<String> options = q.getStringList("options");
            final String correct = q.getString("correct", "").trim().toUpperCase();
            if (question.isEmpty() || options.size() < 2 || correct.isEmpty()) continue;

            // Chỉ ghép 2 đáp án trên 1 dòng khi tổng độ dài <= 38 ký tự để không bị vỡ dòng trên màn hình điện thoại Bedrock
            final StringBuilder optionsText = new StringBuilder();
            for (int i = 0; i < options.size(); i += 2) {
                if (i > 0) {
                    optionsText.append("\n");
                }
                final String leftRaw = options.get(i);
                final String leftEsc = MessageManager.escape(leftRaw);
                if (i + 1 < options.size()) {
                    final String rightRaw = options.get(i + 1);
                    final String rightEsc = MessageManager.escape(rightRaw);
                    if (leftRaw.length() + rightRaw.length() <= 38) {
                        optionsText.append("<white>").append(leftEsc).append("</white>")
                                .append("  <dark_gray>|</dark_gray>  ")
                                .append("<white>").append(rightEsc).append("</white>");
                    } else {
                        optionsText.append("<white>").append(leftEsc).append("</white>\n")
                                .append("<white>").append(rightEsc).append("</white>");
                    }
                } else {
                    optionsText.append("<white>").append(leftEsc).append("</white>");
                }
            }

            final String fullPrompt = "<gray>[" + MessageManager.escape(category) + "]</gray> <yellow>"
                    + MessageManager.escape(question) + "</yellow>\n"
                    + optionsText
                    + "\n<gray>Gõ chữ cái <white>A</white>, <white>B</white>, <white>C</white> hoặc <white>D</white> để chọn!</gray>";
            list.add(new QuestionEntry(
                    GameModeType.MULTIPLE_CHOICE,
                    category,
                    fullPrompt,
                    correct,
                    List.of(correct),
                    true,
                    null,
                    true
            ));
        }
        logger.info("Đã nạp " + list.size() + " câu Multiple Choice.");
        return list.isEmpty() ? null : new ShuffleBag<>(list);
    }

    private static ShuffleBag<QuestionEntry> loadTrivia(final File file, final Logger logger)
            throws IOException, InvalidConfigurationException {
        if (!file.exists()) return null;
        final YamlConfiguration yaml = loadStrictYaml(file);
        final List<Map<?, ?>> rawList = yaml.getMapList("questions");
        final List<QuestionEntry> list = new ArrayList<>();

        for (final Map<?, ?> map : rawList) {
            final String category = getMapString(map, "category", "Kiến thức");
            final String question = getMapString(map, "question", "").trim();
            final boolean ignoreDiacritics = Boolean.parseBoolean(getMapString(map, "ignore-diacritics", "true"));
            final List<String> answers = extractStringList(map.get("answers"));
            if (question.isEmpty() || answers.isEmpty()) continue;

            list.add(new QuestionEntry(
                    GameModeType.TRIVIA,
                    category,
                    "<gray>[" + MessageManager.escape(category) + "]</gray> <yellow>"
                            + MessageManager.escape(question) + "</yellow>",
                    answers.get(0),
                    answers,
                    ignoreDiacritics,
                    null,
                    false
            ));
        }
        logger.info("Đã nạp " + list.size() + " câu Trivia.");
        return list.isEmpty() ? null : new ShuffleBag<>(list);
    }

    private static ShuffleBag<FillBlankSpec> loadFillBlank(final File file, final Logger logger)
            throws IOException, InvalidConfigurationException {
        if (!file.exists()) return null;
        final YamlConfiguration yaml = loadStrictYaml(file);
        final List<Map<?, ?>> rawList = yaml.getMapList("entries");
        final List<FillBlankSpec> list = new ArrayList<>();

        for (final Map<?, ?> map : rawList) {
            final String category = getMapString(map, "category", "Điền từ");
            final String prompt = getMapString(map, "prompt", "").trim();
            final String scramble = getMapString(map, "scramble-phrase", "").trim();
            final boolean ignoreDiacritics = Boolean.parseBoolean(getMapString(map, "ignore-diacritics", "true"));
            final List<String> answers = extractStringList(map.get("answers"));
            if ((prompt.isEmpty() && scramble.isEmpty()) || answers.isEmpty()) continue;
            list.add(new FillBlankSpec(category, prompt, scramble, answers, ignoreDiacritics));
        }
        logger.info("Đã nạp " + list.size() + " câu Fill-in-the-Blank / Tục ngữ.");
        return list.isEmpty() ? null : new ShuffleBag<>(list);
    }

    private static ShuffleBag<String> loadUnscramble(final File file, final Logger logger)
            throws IOException, InvalidConfigurationException {
        if (!file.exists()) return null;
        final YamlConfiguration yaml = loadStrictYaml(file);
        final List<String> words = yaml.getStringList("words").stream()
                .map(String::trim)
                .filter(w -> w.length() >= 3)
                .toList();
        logger.info("Đã nạp " + words.size() + " từ Unscramble.");
        return words.isEmpty() ? null : new ShuffleBag<>(words);
    }

    private static String getMapString(final Map<?, ?> map, final String key, final String fallback) {
        final Object val = map.get(key);
        return val == null ? fallback : String.valueOf(val);
    }

    private static List<String> extractStringList(final Object raw) {
        if (!(raw instanceof List<?> rawList)) {
            return List.of();
        }
        final List<String> out = new ArrayList<>(rawList.size());
        for (final Object o : rawList) {
            if (o != null) {
                final String s = o.toString().trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }
}
