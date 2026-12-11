package vn.soramc.chatgames;

import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import vn.soramc.chatgames.ai.AiQuestionGenerator;
import vn.soramc.chatgames.command.ChatGamesCommand;
import vn.soramc.chatgames.config.MessageManager;
import vn.soramc.chatgames.config.PluginConfig;
import vn.soramc.chatgames.config.RewardConfig;
import vn.soramc.chatgames.game.GameManager;
import vn.soramc.chatgames.game.GameQuestionBank;
import vn.soramc.chatgames.gui.TopLeaderboardGui;
import vn.soramc.chatgames.hook.SoraChatGamesExpansion;
import vn.soramc.chatgames.hook.VaultEconomyHook;
import vn.soramc.chatgames.listener.ChatGameListener;
import vn.soramc.chatgames.listener.PlayerActivityListener;
import vn.soramc.chatgames.reward.RewardService;
import vn.soramc.chatgames.storage.DatabaseManager;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.UUID;
import java.util.logging.Level;

/**
 * SoraChatGames - Plugin minigame chat tiếng Việt xây dựng riêng cho SoraMC (Leaf 26.x / Java 25+).
 */
public final class SoraChatGamesPlugin extends JavaPlugin {

    private static final String[] DEFAULT_RESOURCES = {
            "config.yml",
            "rewards.yml",
            "messages.yml",
            "games/multiple-choice.yml",
            "games/trivia.yml",
            "games/fill-blank.yml",
            "games/unscramble.yml",
            "dictionary/vietnamese_words.txt",
            "dictionary/custom_words.txt"
    };

    private volatile PluginConfig pluginConfig;
    private volatile RewardConfig rewardConfig;
    private volatile MessageManager messages;
    private volatile GameQuestionBank questionBank;

    private VaultEconomyHook vaultHook;
    private Runnable papiUnregister;
    private DatabaseManager database;
    private RewardService rewardService;
    private GameManager gameManager;
    private TopLeaderboardGui topGui;
    private AiQuestionGenerator aiGenerator;

    private BukkitTask topRefreshTask;
    private BukkitTask weeklyCheckTask;

    @Override
    public void onEnable() {
        saveDefaultResources();

        if (!loadAllValidated()) {
            getLogger().severe("Không thể tải cấu hình/ngân hàng câu hỏi mặc định, tắt plugin để đảm bảo an toàn!");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        setupVaultEconomy();

        this.database = new DatabaseManager(this, getDataFolder(), getLogger());
        try {
            this.database.initSync(this.pluginConfig.timezone());
        } catch (final SQLException ex) {
            getLogger().log(Level.SEVERE, "Không thể khởi tạo cơ sở dữ liệu SQLite!", ex);
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        this.rewardService = new RewardService(this);
        this.gameManager = new GameManager(this);
        this.topGui = new TopLeaderboardGui(this);
        this.aiGenerator = new AiQuestionGenerator(this);

        // Nạp cache cho người chơi đang online (phòng trường hợp reload plugin)
        for (final Player p : Bukkit.getOnlinePlayers()) {
            this.database.loadPlayerAsync(p.getUniqueId(), p.getName());
            this.gameManager.markActive(p.getUniqueId());
        }

        // Đăng ký listeners
        final var pm = Bukkit.getPluginManager();
        pm.registerEvents(new ChatGameListener(this), this);
        pm.registerEvents(new PlayerActivityListener(this), this);
        pm.registerEvents(this.topGui, this);

        // Đăng ký lệnh chính /cg (/chatgames, /sorachatgames)
        final PluginCommand cmd = getCommand("sorachatgames");
        if (cmd != null) {
            final ChatGamesCommand executor = new ChatGamesCommand(this);
            cmd.setExecutor(executor);
            cmd.setTabCompleter(executor);
        }

        // Hook PlaceholderAPI nếu có (lưu hàm hủy để gỡ sạch khi onDisable)
        if (pm.isPluginEnabled("PlaceholderAPI")) {
            final SoraChatGamesExpansion expansion = new SoraChatGamesExpansion(this);
            if (expansion.register()) {
                this.papiUnregister = expansion::unregister;
                getLogger().info("Đã móc nối thành công với PlaceholderAPI (%sorachatgames_*%).");
            }
        }

        // Khởi chạy lịch tự động + làm mới Top 10 mỗi 60s + kiểm tra chốt BXH tuần mỗi 5 phút
        this.gameManager.startAutoScheduler();
        this.topRefreshTask = Bukkit.getScheduler().runTaskTimer(
                this, () -> this.database.refreshTopWeeklyAsync(), 20L * 60L, 20L * 60L);
        this.weeklyCheckTask = Bukkit.getScheduler().runTaskTimer(
                this, this::runWeeklyResetCheck, 20L * 5L, 20L * 300L);

        getLogger().info("SoraChatGames v" + getPluginMeta().getVersion() + " đã khởi động thành công!");
    }

    @Override
    public void onDisable() {
        if (this.topRefreshTask != null) this.topRefreshTask.cancel();
        if (this.weeklyCheckTask != null) this.weeklyCheckTask.cancel();
        if (this.papiUnregister != null) {
            try {
                this.papiUnregister.run();
            } catch (final Exception ignored) {
            }
            this.papiUnregister = null;
        }
        if (this.gameManager != null) this.gameManager.shutdown();
        // Rollback mọi phần thưởng /cg claim đã đánh dấu nhưng chưa kịp phát trên Main Thread TRƯỚC khi đóng DB
        if (this.rewardService != null) this.rewardService.shutdown();
        if (this.database != null) this.database.shutdown();
        getLogger().info("SoraChatGames đã tắt an toàn.");
    }

    /**
     * Chạy tác vụ lên Main Thread an toàn, tự bắt IllegalPluginAccessException khi plugin vừa tắt.
     */
    public boolean runSyncSafely(final Runnable task) {
        if (!isEnabled()) {
            return false;
        }
        try {
            Bukkit.getScheduler().runTask(this, task);
            return true;
        } catch (final IllegalPluginAccessException ignored) {
            return false;
        }
    }

    /**
     * Chạy tác vụ trễ lên Main Thread an toàn, tự bắt IllegalPluginAccessException khi plugin vừa tắt.
     */
    public boolean runSyncLaterSafely(final Runnable task, final long delayTicks) {
        if (!isEnabled()) {
            return false;
        }
        try {
            Bukkit.getScheduler().runTaskLater(this, task, delayTicks);
            return true;
        } catch (final IllegalPluginAccessException ignored) {
            return false;
        }
    }

    /**
     * Tải lại nguyên tử: kiểm duyệt hợp lệ toàn bộ config + games/*.yml TRƯỚC khi dừng ván đang chạy và tráo reference.
     */
    public boolean reloadAllConfigs() {
        if (!loadAllValidated()) {
            return false;
        }
        if (this.vaultHook != null) {
            this.vaultHook.refresh();
        }
        this.gameManager.stopActiveRound(false);
        this.gameManager.startAutoScheduler();
        return true;
    }

    private boolean loadAllValidated() {
        try {
            final YamlConfiguration mainYaml = loadStrictYaml(new File(getDataFolder(), "config.yml"));
            final YamlConfiguration rewardsYaml = loadStrictYaml(new File(getDataFolder(), "rewards.yml"));
            final YamlConfiguration messagesYaml = loadStrictYaml(new File(getDataFolder(), "messages.yml"));

            final PluginConfig nextCfg = new PluginConfig(mainYaml);
            final RewardConfig nextRewards = new RewardConfig(rewardsYaml, getLogger());
            final MessageManager nextMessages = new MessageManager(messagesYaml);

            final GameQuestionBank nextBank = new GameQuestionBank();
            nextBank.loadAllStrict(getDataFolder(), getLogger());

            // Chỉ tráo toàn bộ snapshot khi TẤT CẢ file YAML + games/*.yml đều parse sạch 100%
            this.pluginConfig = nextCfg;
            this.rewardConfig = nextRewards;
            this.messages = nextMessages;
            this.questionBank = nextBank;
            return true;
        } catch (final IOException | InvalidConfigurationException ex) {
            getLogger().log(Level.SEVERE, "Lỗi cú pháp YAML khi tải cấu hình/câu hỏi SoraChatGames!", ex);
            return false;
        }
    }

    private static YamlConfiguration loadStrictYaml(final File file) throws IOException, InvalidConfigurationException {
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file);
        return yaml;
    }

    private void saveDefaultResources() {
        for (final String path : DEFAULT_RESOURCES) {
            final File target = new File(getDataFolder(), path);
            if (!target.exists()) {
                saveResource(path, false);
            }
        }
    }

    private void setupVaultEconomy() {
        if (!Bukkit.getPluginManager().isPluginEnabled("Vault")) {
            getLogger().warning("Không tìm thấy Vault — các ván thưởng 50000 tiền sẽ tự chuyển sang thưởng Item.");
            return;
        }
        this.vaultHook = new VaultEconomyHook(this);
        Bukkit.getPluginManager().registerEvents(this.vaultHook, this);
        if (this.vaultHook.isReady()) {
            getLogger().info("Đã móc nối Vault Economy: " + this.vaultHook.providerName());
        } else {
            getLogger().warning("Vault đã cài nhưng chưa có Economy provider (EssentialsX...). Sẽ tự nhận ngay khi provider khởi động.");
        }
    }

    private void runWeeklyResetCheck() {
        this.database.checkAndRunWeeklyResetAsync(
                this.pluginConfig.timezone(),
                this.rewardConfig.weeklyRewards()
        ).thenAccept(didReset -> {
            if (Boolean.TRUE.equals(didReset)) {
                runSyncSafely(() -> Bukkit.broadcast(this.messages.get("weekly-reset-broadcast", true)));
            }
        });
    }

    public boolean isEconomyReady() {
        return this.vaultHook != null && this.vaultHook.isReady();
    }

    public boolean depositEconomy(final UUID uuid, final double amount) {
        return this.vaultHook != null && this.vaultHook.deposit(uuid, amount);
    }

    public PluginConfig pluginConfig() { return this.pluginConfig; }
    public RewardConfig rewardConfig() { return this.rewardConfig; }
    public MessageManager messages() { return this.messages; }
    public DatabaseManager database() { return this.database; }
    public GameQuestionBank questionBank() { return this.questionBank; }
    public RewardService rewards() { return this.rewardService; }
    public GameManager gameManager() { return this.gameManager; }
    public TopLeaderboardGui topGui() { return this.topGui; }
    public AiQuestionGenerator aiGenerator() { return this.aiGenerator; }
}
