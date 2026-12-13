package org.YanPl.manager;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.YanPl.FancyHelper;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SingleLineChart;
import org.bukkit.Bukkit;
import org.bukkit.Server;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class StatsManager {
    private final FancyHelper plugin;
    private final AtomicLong totalInputTokens = new AtomicLong(0);
    private final AtomicLong totalOutputTokens = new AtomicLong(0);
    private final AtomicLong cliEntryCount = new AtomicLong(0);
    private final AtomicLong conversationCount = new AtomicLong(0);
    private final AtomicLong toolSuccessCount = new AtomicLong(0);
    private final AtomicLong toolFailureCount = new AtomicLong(0);
    private final AtomicLong errorCount = new AtomicLong(0);
    private final AtomicLong totalThinkingTimeMs = new AtomicLong(0);
    private final AtomicLong totalTtftMs = new AtomicLong(0);         // 累计首 token 时间（TTFT）
    private final AtomicLong totalResponseTimeMs = new AtomicLong(0); // 累计每轮总耗时
    private final AtomicLong responseCount = new AtomicLong(0);       // 流式响应轮次（平均耗时分母）
    private final AtomicLong searchCount = new AtomicLong(0);         // 搜索调用次数
    private final AtomicLong fetchCount = new AtomicLong(0);          // 网页抓取次数
    private final Gson gson = new Gson();
    private final File dataFile;
    private final Object saveLock = new Object();
    private final long pluginStartTime;
    /**
     * 定时上报调度链是否正在运行（防止配置重载后重复调度）。
     * 用 CAS 保证并发下最多只有一条调度链。
     */
    private final AtomicBoolean schedulerActive = new AtomicBoolean(false);

    public StatsManager(FancyHelper plugin, Metrics metrics) {
        this.plugin = plugin;
        this.dataFile = new File(plugin.getDataFolder(), "stats/data.json");
        this.pluginStartTime = System.currentTimeMillis();
        load();
        registerCharts(metrics);
        startAutoSave();
        if (plugin.getConfigManager().isStatsReportEnabled()) {
            scheduleNextReport();
            plugin.getLogger().info("[StatsManager] 统计上报已启用：每小时以 server-id 匿名上报，无需注册；"
                    + "如需关闭请设置 config.yml 的 settings.stats_report=false");
        } else if (!ConfigManager.FANCY_CONSOLE_ENABLED) {
            // 上报端点在已停运的源站上；此时不看 settings.stats_report，日志里要说清真实原因
            plugin.getLogger().info("[StatsManager] 统计上报已停用：上报服务（FancyConsole）已停运，"
                    + "settings.stats_report 暂不生效");
        } else {
            plugin.getLogger().info("[StatsManager] 统计上报已禁用（settings.stats_report=false），不会定时上报");
        }
    }

    // ==================== 持久化 ====================

    private void startAutoSave() {
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, this::save, 6000L, 6000L);
    }

    private void load() {
        if (!dataFile.exists()) return;
        try (FileReader reader = new FileReader(dataFile, StandardCharsets.UTF_8)) {
            JsonObject json = gson.fromJson(reader, JsonObject.class);
            if (json != null) {
                if (json.has("totalInputTokens")) totalInputTokens.set(json.get("totalInputTokens").getAsLong());
                if (json.has("totalOutputTokens")) totalOutputTokens.set(json.get("totalOutputTokens").getAsLong());
                if (json.has("cliEntryCount")) cliEntryCount.set(json.get("cliEntryCount").getAsLong());
                if (json.has("conversationCount")) conversationCount.set(json.get("conversationCount").getAsLong());
                if (json.has("toolSuccessCount")) toolSuccessCount.set(json.get("toolSuccessCount").getAsLong());
                if (json.has("toolFailureCount")) toolFailureCount.set(json.get("toolFailureCount").getAsLong());
                if (json.has("errorCount")) errorCount.set(json.get("errorCount").getAsLong());
                if (json.has("totalThinkingTimeMs")) totalThinkingTimeMs.set(json.get("totalThinkingTimeMs").getAsLong());
                if (json.has("totalTtftMs")) totalTtftMs.set(json.get("totalTtftMs").getAsLong());
                if (json.has("totalResponseTimeMs")) totalResponseTimeMs.set(json.get("totalResponseTimeMs").getAsLong());
                if (json.has("responseCount")) responseCount.set(json.get("responseCount").getAsLong());
                if (json.has("searchCount")) searchCount.set(json.get("searchCount").getAsLong());
                if (json.has("fetchCount")) fetchCount.set(json.get("fetchCount").getAsLong());
            }
        } catch (Exception e) {
            // 坏 JSON / 字段类型不符 / 读取失败：隔离坏文件后按空统计继续。
            // 此前只 catch IOException，JsonSyntaxException 会穿透构造函数 →
            // onEnable 兜底 catch → 整个插件拒绝启用；坏文件又不会被替换，
            // 形成每次重启都启动失败的崩溃循环。
            File broken = new File(dataFile.getParentFile(),
                    dataFile.getName() + ".broken-" + System.currentTimeMillis());
            boolean backedUp = dataFile.renameTo(broken);
            plugin.getLogger().warning("[StatsManager] 统计数据损坏，已"
                    + (backedUp ? "备份为 " + broken.getName() : "无法备份（继续使用空统计）")
                    + "，本次按空统计启动: " + e.getMessage());
        }
    }

    public void save() {
        synchronized (saveLock) {
            Path tmp = null;
            try {
                if (!dataFile.getParentFile().exists()) {
                    dataFile.getParentFile().mkdirs();
                }
                JsonObject json = new JsonObject();
                json.addProperty("totalInputTokens", totalInputTokens.get());
                json.addProperty("totalOutputTokens", totalOutputTokens.get());
                json.addProperty("cliEntryCount", cliEntryCount.get());
                json.addProperty("conversationCount", conversationCount.get());
                json.addProperty("toolSuccessCount", toolSuccessCount.get());
                json.addProperty("toolFailureCount", toolFailureCount.get());
                json.addProperty("errorCount", errorCount.get());
                json.addProperty("totalThinkingTimeMs", totalThinkingTimeMs.get());
                json.addProperty("totalTtftMs", totalTtftMs.get());
                json.addProperty("totalResponseTimeMs", totalResponseTimeMs.get());
                json.addProperty("responseCount", responseCount.get());
                json.addProperty("searchCount", searchCount.get());
                json.addProperty("fetchCount", fetchCount.get());
                tmp = new File(dataFile.getParentFile(), dataFile.getName() + ".tmp").toPath();
                try (FileWriter writer = new FileWriter(tmp.toFile(), StandardCharsets.UTF_8)) {
                    gson.toJson(json, writer);
                }
                // 原子替换：崩溃/断电发生在写盘中途时，不再留下截断 JSON
                try {
                    Files.move(tmp, dataFile.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                plugin.getLogger().warning("[StatsManager] 保存统计数据失败: " + e.getMessage());
                if (tmp != null) {
                    try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
                }
            }
        }
    }

    // ==================== bStats ====================

    private void registerCharts(Metrics metrics) {
        metrics.addCustomChart(new SingleLineChart("total_tokens", () -> (int) Math.min(getTotalTokens(), Integer.MAX_VALUE)));
        metrics.addCustomChart(new SingleLineChart("cli_entries", () -> (int) Math.min(cliEntryCount.get(), Integer.MAX_VALUE)));
        metrics.addCustomChart(new SingleLineChart("total_conversations", () -> (int) Math.min(conversationCount.get(), Integer.MAX_VALUE)));
    }

    // ==================== 计数器方法 ====================

    public void addTokens(long input, long output) {
        if (input > 0) totalInputTokens.addAndGet(input);
        if (output > 0) totalOutputTokens.addAndGet(output);
    }

    public void incrementCliEntry() {
        cliEntryCount.incrementAndGet();
    }

    public void incrementConversation() {
        conversationCount.incrementAndGet();
    }

    public void incrementToolSuccess() {
        toolSuccessCount.incrementAndGet();
    }

    public void incrementToolFailure() {
        toolFailureCount.incrementAndGet();
    }

    public void incrementErrorCount() {
        errorCount.incrementAndGet();
    }

    public void addThinkingTime(long ms) {
        if (ms > 0) totalThinkingTimeMs.addAndGet(ms);
    }

    /** 记录一次流式响应的首 token 时间（TTFT） */
    public void addTtft(long ms) {
        if (ms >= 0) totalTtftMs.addAndGet(ms);
    }

    /** 记录一次流式响应的总耗时，并计入响应轮次（平均耗时分母） */
    public void addResponseTime(long ms) {
        if (ms >= 0) {
            totalResponseTimeMs.addAndGet(ms);
            responseCount.incrementAndGet();
        }
    }

    public void incrementSearchCount() {
        searchCount.incrementAndGet();
    }

    public void incrementFetchCount() {
        fetchCount.incrementAndGet();
    }

    // ==================== 快照 ====================

    /**
     * 构建当前服务器状态的完整快照，用于上报给 FancyConsole。
     * 计数器传的是当前累计值（非增量），服务端自行计算差值。
     */
    public StatsSnapshot buildSnapshot() {
        StatsSnapshot snap = new StatsSnapshot();

        // 插件 & 服务端环境
        snap.pluginVersion = plugin.getDescription().getVersion();
        Server server = Bukkit.getServer();
        snap.serverSoftware = server.getName() + " " + server.getVersion();
        snap.minecraftVersion = server.getBukkitVersion();
        snap.javaVersion = System.getProperty("java.version", "unknown");
        snap.osName = System.getProperty("os.name", "unknown");
        snap.osArch = System.getProperty("os.arch", "unknown");
        snap.availableProcessors = Runtime.getRuntime().availableProcessors();
        snap.maxMemoryMb = (int) (Runtime.getRuntime().maxMemory() / (1024 * 1024));
        snap.onlineMode = server.getOnlineMode();
        snap.aiProvider = plugin.getConfigManager().getProvider();

        // 累计计数器
        snap.totalInputTokens = totalInputTokens.get();
        snap.totalOutputTokens = totalOutputTokens.get();
        snap.cliEntryCount = (int) cliEntryCount.get();
        snap.conversationCount = (int) conversationCount.get();
        snap.toolSuccessCount = (int) toolSuccessCount.get();
        snap.toolFailureCount = (int) toolFailureCount.get();
        snap.errorCount = (int) errorCount.get();
        snap.totalThinkingTimeMs = totalThinkingTimeMs.get();
        snap.totalTtftMs = totalTtftMs.get();
        snap.totalResponseTimeMs = totalResponseTimeMs.get();
        snap.responseCount = (int) responseCount.get();
        snap.searchCount = (int) searchCount.get();
        snap.fetchCount = (int) fetchCount.get();

        // 运行时快照
        snap.onlinePlayers = server.getOnlinePlayers().size();
        snap.activeCliSessions = plugin.getCliManager().getActivePlayersCount();
        snap.loadedSkills = plugin.getSkillManager().getSkillCount();
        snap.indexedCommands = plugin.getWorkspaceIndexer().getIndexedCommands().size();
        snap.uptimeSeconds = (System.currentTimeMillis() - pluginStartTime) / 1000;

        // 各模式玩家数
        snap.modeYoloCount = 0;
        snap.modeSmartCount = 0;
        snap.modeNormalCount = 0;
        snap.modePlanCount = 0;
        plugin.getCliManager().getSessions().forEach((uuid, session) -> {
            switch (session.getMode()) {
                case YOLO -> snap.modeYoloCount++;
                case SMART -> snap.modeSmartCount++;
                case PLAN -> snap.modePlanCount++;
                default -> snap.modeNormalCount++;
            }
        });

        return snap;
    }

    // ==================== 定时上报 ====================

    /**
     * 计算到下一个整点的延迟毫秒数（每小时上报一次）
     */
    private long millisToNextReport() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime next = now.plusHours(1).truncatedTo(java.time.temporal.ChronoUnit.HOURS);
        return Duration.between(now, next).toMillis();
    }

    /**
     * 调度下一次定时上报
     */
    private void scheduleNextReport() {
        // 统计上报已关闭（含配置重载后关闭的情况），不再调度下一次
        if (!plugin.getConfigManager().isStatsReportEnabled()) {
            schedulerActive.set(false);
            return;
        }
        // 已有一条调度链在运行，避免重载后重复调度（CAS 保证并发下唯一）
        if (!schedulerActive.compareAndSet(false, true)) {
            return;
        }

        long delayMs = millisToNextReport();
        long delayTicks = Math.max(1, delayMs / 50);

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[StatsManager] 距下次上报 " + (delayMs / 1000) + " 秒");
        }

        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> {
            try {
                doReport();
            } catch (Exception e) {
                plugin.getLogger().warning("[StatsManager] 上报失败: " + e.getMessage());
            }
            // 先释放调度标记再调度下一次，保证内部递归链不被打断
            schedulerActive.set(false);
            scheduleNextReport();
        }, delayTicks);
    }

    /**
     * 配置重载后调用：若统计上报已启用，则重新开始定时上报（内部 CAS 自动去重）。
     */
    public void onConfigReload() {
        if (plugin.getConfigManager().isStatsReportEnabled()) {
            scheduleNextReport();
        }
    }

    /**
     * 执行上报
     */
    private void doReport() {
        // 配置重载后关闭统计上报时，跳过已排队的定时任务
        if (!plugin.getConfigManager().isStatsReportEnabled()) {
            return;
        }

        StatsSnapshot snapshot = buildSnapshot();
        boolean success = plugin.getFancyConsoleManager().reportStats(snapshot);
        // 上报失败不报错（静默后台任务），仅调试模式记录成功
        if (success && plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[StatsManager] 上报成功");
        }
    }

    // ==================== getter ====================

    public long getTotalTokens() {
        return totalInputTokens.get() + totalOutputTokens.get();
    }

    public int getTotalTokensInt() {
        return (int) Math.min(getTotalTokens(), Integer.MAX_VALUE);
    }

    public int getCliEntryCount() {
        return (int) Math.min(cliEntryCount.get(), Integer.MAX_VALUE);
    }

    public int getConversationCount() {
        return (int) Math.min(conversationCount.get(), Integer.MAX_VALUE);
    }

    // ==================== 数据类 ====================

    /**
     * 统计数据快照，用于上报给 FancyConsole
     */
    public static class StatsSnapshot {
        // 环境信息
        public String pluginVersion;
        public String serverSoftware;
        public String minecraftVersion;
        public String javaVersion;
        public String osName;
        public String osArch;
        public int availableProcessors;
        public int maxMemoryMb;
        public boolean onlineMode;
        public String aiProvider;

        // 累计计数器
        public long totalInputTokens;
        public long totalOutputTokens;
        public int cliEntryCount;
        public int conversationCount;
        public int toolSuccessCount;
        public int toolFailureCount;
        public int errorCount;
        public long totalThinkingTimeMs;
        public long totalTtftMs;
        public long totalResponseTimeMs;
        public int responseCount;
        public int searchCount;
        public int fetchCount;

        // 运行时快照
        public int onlinePlayers;
        public int activeCliSessions;
        public int loadedSkills;
        public int indexedCommands;
        public long uptimeSeconds;

        // 各模式玩家数
        public int modeYoloCount;
        public int modeSmartCount;
        public int modeNormalCount;
        public int modePlanCount;
    }
}
