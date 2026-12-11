package vn.soramc.chatgames.ai;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import vn.soramc.chatgames.SoraChatGamesPlugin;
import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.config.PluginConfig;
import vn.soramc.chatgames.model.GameModeType;
import vn.soramc.chatgames.util.TextNormalizer;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bộ sinh câu hỏi AI theo lô (TẮT mặc định trong config.yml) dùng Java HttpClient tích hợp sẵn.
 * Hỗ trợ mọi endpoint chuẩn OpenAI-compatible (Gemini API, OpenAI, Groq, DeepSeek, Ollama).
 * Tự chia lô, kiểm duyệt cấu trúc nghiêm ngặt, lọc trùng và lưu ra file games/ai_staging_<mode>.yml.
 */
public final class AiQuestionGenerator {

    private static final Gson GSON = new Gson();
    private final SoraChatGamesPlugin plugin;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public AiQuestionGenerator(final SoraChatGamesPlugin plugin) {
        this.plugin = plugin;
    }

    public void generateAsync(final CommandSender sender, final GameModeType mode, final int requestedCount, final String topic) {
        final PluginConfig cfg = this.plugin.pluginConfig();
        if (!cfg.aiEnabled()) {
            sender.sendMessage(this.plugin.messages().parse(
                    "<red>AI Generator đang tắt trong config.yml (ai-generator.enabled: false).</red>"));
            return;
        }
        if (cfg.aiApiUrl().isBlank() || cfg.aiApiKey().isBlank() || cfg.aiApiKey().contains("PUT_YOUR_API_KEY")) {
            sender.sendMessage(this.plugin.messages().parse(
                    "<red>Vui lòng cấu hình ai-generator.api-url và ai-generator.api-key trong config.yml.</red>"));
            return;
        }
        if (mode != GameModeType.MULTIPLE_CHOICE && mode != GameModeType.TRIVIA
                && mode != GameModeType.FILL_BLANK && mode != GameModeType.UNSCRAMBLE) {
            sender.sendMessage(this.plugin.messages().parse(
                    "<red>AI Generator chỉ hỗ trợ: multiple-choice, trivia, fill-blank, unscramble.</red>"));
            return;
        }
        if (!this.running.compareAndSet(false, true)) {
            sender.sendMessage(this.plugin.messages().parse("<yellow>Đang có một tiến trình AI Generator khác chạy!</yellow>"));
            return;
        }

        final int total = Math.min(500, Math.max(5, requestedCount));
        final int batchSize = cfg.aiBatchSize();
        final String safeTopic = (topic == null || topic.isBlank()) ? "Minecraft, SoraMC, Toán Lý Hóa THPT và kiến thức Việt Nam" : topic;

        sender.sendMessage(this.plugin.messages().parse(
                "<green>Đang khởi chạy AI sinh <yellow>" + total + "</yellow> mục cho <aqua>" + mode.id()
                        + "</aqua> (chủ đề: " + MessageManager.escape(safeTopic) + ")...</green>"));

        CompletableFuture.runAsync(() -> {
            try (final HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(cfg.aiTimeoutSeconds()))
                    .build()) {

                final List<JsonObject> collected = new ArrayList<>();
                final Set<String> seenKeys = new HashSet<>();
                final int batches = (int) Math.ceil((double) total / batchSize);

                for (int b = 0; b < batches && collected.size() < total; b++) {
                    final int need = Math.min(batchSize, total - collected.size());
                    final String prompt = buildPrompt(mode, need, safeTopic, b + 1);
                    final String rawContent = callChatCompletions(client, cfg, prompt);
                    final JsonArray arr = extractJsonArray(rawContent);
                    if (arr == null) continue;

                    for (final JsonElement el : arr) {
                        if (el == null || !el.isJsonObject()) continue;
                        try {
                            final JsonObject obj = el.getAsJsonObject();
                            final String dedupeKey = validateAndKey(mode, obj);
                            if (dedupeKey != null && seenKeys.add(dedupeKey)) {
                                collected.add(obj);
                            }
                        } catch (final RuntimeException ignored) {
                            // Bỏ qua riêng phần tử JSON lệch schema mà không làm hỏng cả lô
                        }
                    }
                }

                final File outFile = writeOutputYaml(mode, collected, cfg.aiWriteToStaging());
                this.plugin.runSyncSafely(() -> sender.sendMessage(
                        this.plugin.messages().parse("<green>AI đã sinh xong <yellow>" + collected.size()
                                + "</yellow> mục hợp lệ -> <aqua>games/" + MessageManager.escape(outFile.getName())
                                + "</aqua>. Kiểm duyệt rồi gộp & chạy /cg reload!</green>")));
            } catch (final Exception ex) {
                this.plugin.getLogger().warning("Lỗi AI Generator: " + ex.getMessage());
                final String errText = MessageManager.escape(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
                this.plugin.runSyncSafely(() -> sender.sendMessage(
                        this.plugin.messages().parse("<red>Lỗi khi gọi AI Generator: " + errText + "</red>")));
            } finally {
                this.running.set(false);
            }
        });
    }

    private String callChatCompletions(final HttpClient client, final PluginConfig cfg, final String userPrompt)
            throws IOException, InterruptedException {
        final JsonObject payload = new JsonObject();
        payload.addProperty("model", cfg.aiModel());
        payload.addProperty("temperature", 0.7);

        final JsonArray messages = new JsonArray();
        final JsonObject sys = new JsonObject();
        sys.addProperty("role", "system");
        sys.addProperty("content", "Bạn là trợ lý tạo câu hỏi minigame Minecraft tiếng Việt. CHỈ trả về JSON Array thuần hợp lệ, không kèm markdown hay giải thích.");
        messages.add(sys);

        final JsonObject usr = new JsonObject();
        usr.addProperty("role", "user");
        usr.addProperty("content", userPrompt);
        messages.add(usr);
        payload.add("messages", messages);

        final HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(cfg.aiApiUrl()))
                .timeout(Duration.ofSeconds(cfg.aiTimeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + cfg.aiApiKey())
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload)))
                .build();

        final HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HTTP " + resp.statusCode());
        }
        final JsonElement parsed = JsonParser.parseString(resp.body());
        if (!parsed.isJsonObject()) {
            throw new IOException("Phản hồi AI không phải JSON Object");
        }
        final JsonObject root = parsed.getAsJsonObject();
        final JsonArray choices = getArraySafe(root, "choices");
        if (choices == null || choices.isEmpty() || !choices.get(0).isJsonObject()) {
            throw new IOException("Phản hồi AI không có trường choices hợp lệ");
        }
        final JsonElement msgEl = choices.get(0).getAsJsonObject().get("message");
        if (msgEl == null || !msgEl.isJsonObject()) {
            throw new IOException("Phản hồi AI không có trường message hợp lệ");
        }
        final String content = getStringSafe(msgEl.getAsJsonObject(), "content", "");
        if (content.isEmpty()) {
            throw new IOException("Phản hồi AI không có nội dung message.content");
        }
        return content;
    }

    private static String buildPrompt(final GameModeType mode, final int count, final String topic, final int batchNum) {
        return switch (mode) {
            case MULTIPLE_CHOICE -> "Tạo đúng " + count + " câu trắc nghiệm tiếng Việt (đợt " + batchNum + ") về chủ đề: " + topic
                    + ". Trả về JSON array các object dạng {\"category\":\"...\",\"question\":\"...\",\"options\":[\"A. ...\",\"B. ...\",\"C. ...\",\"D. ...\"],\"correct\":\"A\"}. Đáp án chính xác tuyệt đối, ngắn gọn.";
            case TRIVIA -> "Tạo đúng " + count + " câu hỏi đáp ngắn tiếng Việt (đợt " + batchNum + ") về chủ đề: " + topic
                    + ". Trả về JSON array dạng {\"category\":\"...\",\"question\":\"...\",\"answers\":[\"đáp án chính\",\"đồng nghĩa\"]}. Đáp án ngắn 1-3 từ hoặc số nguyên, không bắt đầu bằng dấu /.";
            case FILL_BLANK -> "Tạo đúng " + count + " câu điền 1 từ còn thiếu (____) (đợt " + batchNum + ") về chủ đề: " + topic
                    + ". Trả về JSON array dạng {\"category\":\"...\",\"prompt\":\"... ____ ...\",\"answers\":[\"từ\"]}.";
            case UNSCRAMBLE -> "Tạo đúng " + count + " từ đơn tiếng Anh Minecraft hoặc từ không dấu ngắn 4-8 ký tự (đợt " + batchNum + ") về chủ đề: " + topic
                    + ". Trả về JSON array dạng {\"word\":\"DIAMOND\"}.";
            default -> "[]";
        };
    }

    private static JsonArray extractJsonArray(final String raw) {
        if (raw == null) return null;
        final int start = raw.indexOf('[');
        final int end = raw.lastIndexOf(']');
        if (start < 0 || end <= start) return null;
        try {
            final JsonElement el = JsonParser.parseString(raw.substring(start, end + 1));
            return el.isJsonArray() ? el.getAsJsonArray() : null;
        } catch (final Exception ignored) {
            return null;
        }
    }

    private static String validateAndKey(final GameModeType mode, final JsonObject obj) {
        return switch (mode) {
            case MULTIPLE_CHOICE -> {
                final String q = getStringSafe(obj, "question", "").trim();
                final String c = getStringSafe(obj, "correct", "").trim().toUpperCase();
                final List<String> opts = getStringListSafe(obj, "options");
                if (q.isEmpty() || opts.size() != 4 || !Set.of("A", "B", "C", "D").contains(c)) yield null;
                yield TextNormalizer.normalizeFolded(q);
            }
            case TRIVIA -> {
                final String q = getStringSafe(obj, "question", "").trim();
                final List<String> ans = getStringListSafe(obj, "answers");
                if (q.isEmpty() || ans.isEmpty()) yield null;
                yield TextNormalizer.normalizeFolded(q);
            }
            case FILL_BLANK -> {
                final String p = getStringSafe(obj, "prompt", "").trim();
                final List<String> ans = getStringListSafe(obj, "answers");
                if (p.isEmpty() || ans.isEmpty()) yield null;
                yield TextNormalizer.normalizeFolded(p);
            }
            case UNSCRAMBLE -> {
                final String w = getStringSafe(obj, "word", "").trim().toUpperCase();
                if (w.length() < 4 || w.length() > 10 || w.contains(" ")) yield null;
                yield w;
            }
            default -> null;
        };
    }

    private static String getStringSafe(final JsonObject obj, final String key, final String fallback) {
        final JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) {
            return fallback;
        }
        return el.getAsString();
    }

    private static JsonArray getArraySafe(final JsonObject obj, final String key) {
        final JsonElement el = obj.get(key);
        return (el != null && el.isJsonArray()) ? el.getAsJsonArray() : null;
    }

    private static List<String> getStringListSafe(final JsonObject obj, final String key) {
        final JsonArray arr = getArraySafe(obj, key);
        if (arr == null) return List.of();
        final List<String> out = new ArrayList<>(arr.size());
        for (final JsonElement e : arr) {
            if (e != null && e.isJsonPrimitive()) {
                final String s = e.getAsString().trim();
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    private File writeOutputYaml(final GameModeType mode, final List<JsonObject> items, final boolean staging) throws IOException {
        final File gamesDir = new File(this.plugin.getDataFolder(), "games");
        gamesDir.mkdirs();
        final String fileName = (staging ? "ai_staging_" : "ai_") + mode.id() + ".yml";
        final File out = new File(gamesDir, fileName);
        final YamlConfiguration yaml = new YamlConfiguration();

        switch (mode) {
            case MULTIPLE_CHOICE -> {
                int idx = 1;
                for (final JsonObject obj : items) {
                    final String base = "questions.ai_" + (idx++);
                    yaml.set(base + ".category", getStringSafe(obj, "category", "AI"));
                    yaml.set(base + ".question", getStringSafe(obj, "question", "").trim());
                    yaml.set(base + ".options", getStringListSafe(obj, "options"));
                    yaml.set(base + ".correct", getStringSafe(obj, "correct", "").trim().toUpperCase());
                }
            }
            case TRIVIA -> {
                final List<Map<String, Object>> list = new ArrayList<>();
                for (final JsonObject obj : items) {
                    final Map<String, Object> m = new LinkedHashMap<>();
                    m.put("category", getStringSafe(obj, "category", "AI"));
                    m.put("question", getStringSafe(obj, "question", "").trim());
                    m.put("answers", getStringListSafe(obj, "answers"));
                    m.put("ignore-diacritics", true);
                    list.add(m);
                }
                yaml.set("questions", list);
            }
            case FILL_BLANK -> {
                final List<Map<String, Object>> list = new ArrayList<>();
                for (final JsonObject obj : items) {
                    final Map<String, Object> m = new LinkedHashMap<>();
                    m.put("category", getStringSafe(obj, "category", "AI"));
                    m.put("prompt", getStringSafe(obj, "prompt", "").trim());
                    m.put("answers", getStringListSafe(obj, "answers"));
                    m.put("ignore-diacritics", true);
                    list.add(m);
                }
                yaml.set("entries", list);
            }
            case UNSCRAMBLE -> {
                final List<String> words = items.stream()
                        .map(o -> getStringSafe(o, "word", "").trim().toUpperCase())
                        .filter(w -> !w.isEmpty())
                        .toList();
                yaml.set("words", words);
            }
            default -> { }
        }
        yaml.save(out);
        return out;
    }
}
