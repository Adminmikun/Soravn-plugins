package vn.soramc.chatgames.model;

import vn.soramc.chatgames.util.TextNormalizer;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Đại diện bất biến cho một câu hỏi đã được dựng sẵn để phát lên chat.
 */
public final class QuestionEntry {

    private final GameModeType mode;
    private final String category;
    private final String prompt;
    private final String displayAnswer;
    private final Set<String> normalizedAnswers;
    private final boolean ignoreDiacritics;
    private final String hint;
    private final boolean multipleChoice;

    public QuestionEntry(
            final GameModeType mode,
            final String category,
            final String prompt,
            final String displayAnswer,
            final List<String> acceptedAnswers,
            final boolean ignoreDiacritics,
            final String hint,
            final boolean multipleChoice
    ) {
        this.mode = mode;
        this.category = category == null ? "" : category;
        this.prompt = prompt;
        this.displayAnswer = displayAnswer;
        this.ignoreDiacritics = ignoreDiacritics;
        this.hint = hint;
        this.multipleChoice = multipleChoice;
        this.normalizedAnswers = acceptedAnswers.stream()
                .map(a -> TextNormalizer.normalize(a, ignoreDiacritics))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    public GameModeType mode() {
        return this.mode;
    }

    public String category() {
        return this.category;
    }

    public String prompt() {
        return this.prompt;
    }

    public String displayAnswer() {
        return this.displayAnswer;
    }

    public boolean ignoreDiacritics() {
        return this.ignoreDiacritics;
    }

    public String hint() {
        return this.hint;
    }

    public boolean isMultipleChoice() {
        return this.multipleChoice;
    }

    public boolean matches(final String rawInput) {
        final String normalized = TextNormalizer.normalize(rawInput, this.ignoreDiacritics);
        return !normalized.isEmpty() && this.normalizedAnswers.contains(normalized);
    }

    public int referenceAnswerLength() {
        return this.displayAnswer == null ? 1 : Math.max(1, this.displayAnswer.length());
    }
}
