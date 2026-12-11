package vn.soramc.soracheck.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import vn.soramc.soracheck.SoraCheckPlugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Staff Alert & Rate-Limit-Safe Discord Webhook Batch Dispatcher (V5).
 * - Bounded ArrayBlockingQueue(200) prevents OOM if Discord is unreachable.
 * - Single dedicated daemon worker coalesces alerts over a 3s window (up to 10 lines/post)
 *   and respects HTTP 429 Retry-After without blocking Main Thread or ForkJoinPool.
 * - Hardened against Discord Mention Injection (@everyone, @here, <@&role>):
 *   always attaches "allowed_mentions": {"parse": []} AND neutralizes '@' with zero-width space.
 */
public final class AlertManager {

    private static final int WEBHOOK_QUEUE_CAPACITY = 200;
    private static final int MAX_LINES_PER_BATCH = 10;
    private static final long BATCH_COALESCE_MS = 3000L;

    private final SoraCheckPlugin plugin;
    private final Set<UUID> alertsDisabled = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> cooldowns = new ConcurrentHashMap<>();

    private final ArrayBlockingQueue<String> webhookQueue = new ArrayBlockingQueue<>(WEBHOOK_QUEUE_CAPACITY);
    private final AtomicInteger droppedWebhookCount = new AtomicInteger(0);
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final HttpClient httpClient;
    private final Thread webhookWorker;

    private volatile String prefix = "&8[&bSora&fCheck&8] &r";
    private volatile boolean consoleLog = true;
    private volatile long cooldownMs = 4000L;
    private volatile String webhookUrl = "";

    public AlertManager(SoraCheckPlugin plugin) {
        this.plugin = plugin;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        reload();

        this.webhookWorker = new Thread(this::webhookLoop, "SoraCheck-DiscordWorker");
        this.webhookWorker.setDaemon(true);
        this.webhookWorker.start();
    }

    public void reload() {
        var cfg = plugin.getConfig();
        this.prefix = cfg.getString("general.prefix", "&8[&bSora&fCheck&8] &r");
        this.consoleLog = cfg.getBoolean("general.log-to-console",
                cfg.getBoolean("general.console-log", true));
        this.cooldownMs = cfg.getLong("general.alert-cooldown-seconds", 4L) * 1000L;
        this.webhookUrl = cfg.getString("general.discord-webhook-url", "").trim();
    }

    public String color(String msg) {
        return ChatColor.translateAlternateColorCodes('&', msg);
    }

    public String getPrefix() {
        return color(prefix);
    }

    public boolean toggleAlerts(UUID uuid) {
        if (alertsDisabled.contains(uuid)) {
            alertsDisabled.remove(uuid);
            return true;
        }
        alertsDisabled.add(uuid);
        return false;
    }

    public void onPlayerQuit(UUID uuid) {
        alertsDisabled.remove(uuid);
    }

    public void alert(String playerName, String module, String detail) {
        alert(playerName, module, detail, true);
    }

    public void alert(String playerName, String module, String detail, boolean respectCooldown) {
        long now = System.currentTimeMillis();
        if (respectCooldown && cooldownMs > 0) {
            String key = playerName.toLowerCase() + "|" + module + "|" + detail;
            Long last = cooldowns.get(key);
            if (last != null && (now - last) < cooldownMs) return;
            cooldowns.put(key, now);
            if (cooldowns.size() > 500) {
                cooldowns.entrySet().removeIf(e -> (now - e.getValue()) > Math.max(cooldownMs * 2, 30000L));
            }
        }

        String formatted = getPrefix() + color("&e" + playerName + " &7[&c" + module + "&7] &f" + detail);
        String plain = ChatColor.stripColor(color(detail));

        if (consoleLog) {
            plugin.getLogger().warning("[" + module + "] " + playerName + " -> " + plain);
        }

        if (!plugin.isEnabled()) return;

        Runnable broadcastTask = () -> {
            for (Player staff : Bukkit.getOnlinePlayers()) {
                if (staff.hasPermission("soracheck.alerts") && !alertsDisabled.contains(staff.getUniqueId())) {
                    staff.sendMessage(formatted);
                }
            }
        };

        if (Bukkit.isPrimaryThread()) {
            broadcastTask.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, broadcastTask);
        }

        enqueueDiscordLine("**[" + module + "]** `" + playerName + "` — " + plain);
    }

    public void sendDiscordRaw(String markdownLine) {
        if (markdownLine == null || markdownLine.isBlank()) return;
        enqueueDiscordLine(markdownLine);
    }

    /**
     * Neutralizes Discord mentions (@everyone, @here, <@&role>, <@user>) and strips control newlines.
     */
    public static String sanitizeForDiscord(String line) {
        if (line == null) return "";
        return line.replace("@", "@\u200B")
                .replace("\r", " ")
                .replace("\n", " ");
    }

    /**
     * Builds the Discord Webhook JSON payload with strict allowed_mentions: {"parse": []}.
     */
    public static JsonObject buildDiscordPayload(String content) {
        JsonObject payload = new JsonObject();
        payload.addProperty("username", "SoraCheck V7");
        payload.addProperty("content", content);
        JsonObject allowedMentions = new JsonObject();
        allowedMentions.add("parse", new JsonArray());
        payload.add("allowed_mentions", allowedMentions);
        return payload;
    }

    private void enqueueDiscordLine(String line) {
        String url = this.webhookUrl;
        if (url.isEmpty() || !url.startsWith("https://") || !running.get()) return;
        String safe = sanitizeForDiscord(line);
        String clipped = safe.length() > 350 ? safe.substring(0, 347) + "..." : safe;
        if (!webhookQueue.offer(clipped)) {
            droppedWebhookCount.incrementAndGet();
        }
    }

    private void webhookLoop() {
        List<String> batch = new ArrayList<>(MAX_LINES_PER_BATCH);
        while (running.get()) {
            try {
                String first = webhookQueue.poll(1, TimeUnit.SECONDS);
                if (first == null) continue;
                batch.clear();
                batch.add(first);

                long deadline = System.currentTimeMillis() + BATCH_COALESCE_MS;
                while (batch.size() < MAX_LINES_PER_BATCH && running.get()) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    String next = webhookQueue.poll(Math.min(remain, 250L), TimeUnit.MILLISECONDS);
                    if (next != null) {
                        batch.add(next);
                    }
                }

                String url = this.webhookUrl;
                if (url.isEmpty() || !url.startsWith("https://")) continue;

                int dropped = droppedWebhookCount.getAndSet(0);
                StringBuilder sb = new StringBuilder();
                for (String line : batch) {
                    if (sb.length() + line.length() + 2 > 1850) {
                        if (!webhookQueue.offer(line)) dropped++;
                        continue;
                    }
                    if (!sb.isEmpty()) sb.append('\n');
                    sb.append(line);
                }
                if (dropped > 0) {
                    sb.append("\n_...va ").append(dropped).append(" canh bao bi bo qua do hang doi day._");
                }

                postToDiscord(url, sb.toString());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable ignored) {
            }
        }
    }

    private void postToDiscord(String url, String content) {
        try {
            JsonObject payload = buildDiscordPayload(content);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("User-Agent", "SoraCheck/7.0")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();

            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            if (resp.statusCode() == 429) {
                long retryMs = resp.headers().firstValue("Retry-After")
                        .map(s -> {
                            try {
                                double sec = Double.parseDouble(s.trim());
                                return (long) Math.min(Math.max(sec * 1000.0, 1000.0), 15000.0);
                            } catch (NumberFormatException e) {
                                return 2500L;
                            }
                        }).orElse(2500L);
                Thread.sleep(retryMs);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    public void shutdown() {
        running.set(false);
        webhookWorker.interrupt();
        try {
            webhookWorker.join(1500L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        webhookQueue.clear();
        cooldowns.clear();
        alertsDisabled.clear();
    }
}
