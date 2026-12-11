package vn.soramc.chatgames.game;

import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.model.GameModeType;
import vn.soramc.chatgames.model.QuestionEntry;
import vn.soramc.chatgames.util.ShuffleBag;
import vn.soramc.chatgames.util.TextNormalizer;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Nạp kho từ điển tiếng Việt phẳng (vietnamese_words.txt + custom_words.txt) vào HashSet O(1)
 * và dựng các nhóm ghép từ 2 tiếng (ví dụ "Mặt ____" -> chấp nhận cả "mặt trời" lẫn "trời").
 */
public final class DictionaryManager {

    private record PromptGroup(String promptDisplay, List<String> validAnswers, String sampleAnswer) {
    }

    private final Set<String> allFoldedWords = new HashSet<>();
    private ShuffleBag<PromptGroup> promptBag;

    public void load(final File dictionaryFolder, final Logger logger) {
        this.allFoldedWords.clear();
        final Map<String, Set<String>> byFirstSyllable = new HashMap<>();

        loadFile(new File(dictionaryFolder, "vietnamese_words.txt"), byFirstSyllable, logger);
        loadFile(new File(dictionaryFolder, "custom_words.txt"), byFirstSyllable, logger);

        final List<PromptGroup> groups = new ArrayList<>();
        for (final Map.Entry<String, Set<String>> entry : byFirstSyllable.entrySet()) {
            final Set<String> fullWords = entry.getValue();
            // Chỉ chọn các tiếng mồi có ít nhất 3 từ ghép duy nhất hợp lệ để người chơi dễ tư duy
            if (fullWords.size() >= 3) {
                final String prefix = entry.getKey();
                final String capitalized = prefix.substring(0, 1).toUpperCase() + prefix.substring(1);

                // Chấp nhận CẢ cụm từ đầy đủ ("mặt trời") LẪN tiếng còn thiếu ("trời")
                final Set<String> accepted = new LinkedHashSet<>();
                String sample = "";
                for (final String word : fullWords) {
                    if (sample.isEmpty()) {
                        sample = word;
                    }
                    accepted.add(word);
                    final String[] parts = word.split(" ");
                    if (parts.length == 2 && !parts[1].isEmpty()) {
                        accepted.add(parts[1]);
                    }
                }

                groups.add(new PromptGroup(
                        "<yellow>Điền từ còn thiếu (hoặc cả cụm): <white><bold>"
                                + MessageManager.escape(capitalized) + " ____</bold></white></yellow>",
                        List.copyOf(accepted),
                        sample
                ));
            }
        }

        this.promptBag = groups.isEmpty() ? null : new ShuffleBag<>(groups);
        logger.info("Đã nạp từ điển tiếng Việt: " + this.allFoldedWords.size()
                + " từ (" + groups.size() + " nhóm ghép từ).");
    }

    private void loadFile(final File file, final Map<String, Set<String>> byFirstSyllable, final Logger logger) {
        if (!file.exists()) {
            return;
        }
        try (final BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                final String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                final String strict = TextNormalizer.normalizeStrict(trimmed);
                final String folded = TextNormalizer.normalizeFolded(trimmed);
                if (strict.isEmpty() || folded.isEmpty()) {
                    continue;
                }
                this.allFoldedWords.add(folded);

                final String[] parts = strict.split(" ");
                if (parts.length == 2) {
                    byFirstSyllable.computeIfAbsent(parts[0], k -> new LinkedHashSet<>()).add(strict);
                }
            }
        } catch (final IOException ex) {
            logger.warning("Không thể đọc file từ điển " + file.getName() + ": " + ex.getMessage());
        }
    }

    public boolean hasPrompts() {
        return this.promptBag != null;
    }

    public int wordCount() {
        return this.allFoldedWords.size();
    }

    public QuestionEntry nextWordMatchQuestion() {
        if (this.promptBag == null) {
            return new QuestionEntry(
                    GameModeType.WORD_MATCH,
                    "Từ điển",
                    "<yellow>Điền từ còn thiếu (hoặc cả cụm): <white><bold>Sora ____</bold></white></yellow>",
                    "sora chill",
                    List.of("sora chill", "chill"),
                    true,
                    null,
                    false
            );
        }
        final PromptGroup group = this.promptBag.next();
        return new QuestionEntry(
                GameModeType.WORD_MATCH,
                "Tiếng Việt",
                group.promptDisplay(),
                group.sampleAnswer() + " (hoặc từ hợp lệ khác)",
                group.validAnswers(),
                true,
                null,
                false
        );
    }
}
