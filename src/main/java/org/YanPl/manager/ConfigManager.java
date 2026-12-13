package org.YanPl.manager;

import org.YanPl.FancyHelper;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ConfigManager {
    /**
     * 配置管理器：负责检测配置版本、更新默认配置、加载配置并提供便捷的 getter。
     */
    private final FancyHelper plugin;
    private FileConfiguration config;
    private FileConfiguration playerData;
    private File playerDataFile;
    private boolean configLoadFailed = false;
    private String configLoadError = "";
    private boolean legacyPlayerListMigrationNeeded = false;

    private static final String SKILL_PRIMARY_MIRROR = "https://fancy-skill.baicaizhale.top/";
    private static final String SKILL_REPO_BASE = "https://raw.githubusercontent.com/baicaizhale/FancySkillMarket/main/";
    private static final String SKILL_UPDATE_MIRROR = "https://ghproxy.vip/";

    // 插件更新相关
    private static final String PLUGIN_VERSION_API = "https://fancy-version.baicaizhale.top/api/plugin/latest";
    private static final String PLUGIN_CDN_BASE = "https://fancy.baicaizhale.top/";

    /**
     * FancyConsole 服务总开关（写死在代码里，不做成配置项）。作者的服务器已停运：
     * Fancy 模型、注册绑定、健康监控、公告、统计/错误上报、fancy-version 更新源与下载 CDN、
     * Skill 主源、ProtocolLib 下载镜像、文件预览上传、搜索/抓取代理一律停用；
     * provider.* 里还写着 fancy 的配置自动落到 BYOK。服务恢复后改回 true 即可。
     */
    public static final boolean FANCY_CONSOLE_ENABLED = false;

    /** 停用期间，provider.* 的 Fancy 取值（fancy / fancy-xxx）落到对应的 BYOK 默认值 */
    private static String offFallback(String value, String fallback) {
        if (FANCY_CONSOLE_ENABLED || value == null) {
            return value;
        }
        String v = value.trim().toLowerCase();
        return v.equals("fancy") || v.startsWith("fancy-") ? fallback : value;
    }

    /** 停用期间，仍指向 FancyConsole（*.baicaizhale.top）的代理地址视为未填 */
    private String withoutFancyHost(String url) {
        if (FANCY_CONSOLE_ENABLED || url == null) {
            return url;
        }
        return url.toLowerCase().contains(".baicaizhale.top") ? "" : url;
    }

    public ConfigManager(FancyHelper plugin) {
        this.plugin = plugin;
        ensureConfigRepaired();
        checkAndUpdateConfig();
        loadConfig();
        loadPlayerData();
    }

    // ============================================================
    // FancyConsole 配置
    // ============================================================

    /**
     * 获取 FancyConsole API 地址（源站 8443 直连优先，链路失败自动回退 CF 隧道，
     * 详见 {@link org.YanPl.api.FancyDirect}）
     */
    public String getFancyApiUrl() {
        return org.YanPl.api.FancyDirect.baseUrl();
    }

    /**
     * 获取 FancyConsole 主模型
     */
    public String getFancyModel() {
        return config.getString("fancy.model", "toter-claude-opus-4-5");
    }

    /**
     * 获取主对话采样温度。
     * 返回 null 表示未配置（不发送 temperature 字段，跟随模型默认）；
     * 返回 0 表示真正传入 temperature=0（完全确定性输出）。
     */
    public Double getFancyTemperature() {
        if (!config.contains("fancy.temperature")) {
            return null;
        }
        return config.getDouble("fancy.temperature");
    }

    // ============================================================
    // 提供商配置
    // ============================================================

    /**
     * 获取 AI 提供商
     * @return fancy | openai | cloudflare | deepseek
     */
    public String getProvider() {
        // 新版结构: provider.ai
        String aiProvider = config.getString("provider.ai", null);
        if (aiProvider != null) return offFallback(aiProvider, "deepseek");
        // 旧版兼容: provider 直接是字符串
        return offFallback(config.getString("provider", "fancy"), "deepseek");
    }

    /**
     * 获取搜索 API 提供商
     * @return fancy-tavily | fancy-metaso | tavily | metaso | deepseek
     */
    public String getSearchProvider() {
        return offFallback(config.getString("provider.search", "fancy-tavily"), "deepseek");
    }

    /**
     * 获取网页抓取提供商
     * @return fancy | deepseek | none
     */
    public String getJinaProvider() {
        return offFallback(config.getString("provider.jina", "fancy"), "deepseek");
    }

    /**
     * 是否使用 FancyConsole 作为 AI 提供商
     */
    public boolean isFancyConsoleAi() {
        return "fancy".equals(getProvider());
    }

    /**
     * 是否使用 FancyConsole 作为搜索代理
     */
    public boolean isFancyConsoleSearch() {
        return "fancy-tavily".equals(getSearchProvider()) || "fancy-metaso".equals(getSearchProvider());
    }

    /**
     * 是否使用 FancyConsole 作为网页抓取代理
     */
    public boolean isFancyConsoleJina() {
        return "fancy".equals(getJinaProvider());
    }

    /**
     * 加载玩家数据配置文件
     */
    public void loadPlayerData() {
        playerDataFile = new File(plugin.getDataFolder(), "playerdata.yml");
        if (!playerDataFile.exists()) {
            try {
                playerDataFile.createNewFile();
            } catch (IOException e) {
                plugin.getLogger().severe("无法创建 playerdata.yml: " + e.getMessage());
            }
        }
        playerData = YamlConfiguration.loadConfiguration(playerDataFile);
    }

    /**
     * 保存玩家数据配置文件
     */
    public void savePlayerData() {
        try {
            playerData.save(playerDataFile);
        } catch (IOException e) {
            plugin.getLogger().warning("无法保存玩家数据: " + e.getMessage());
        }
    }

    /**
     * 检查并更新配置文件版本。
     * 当插件版本与配置版本不一致时，备份旧配置并迁移配置项。
     */
    private void checkAndUpdateConfig() {
        File configFile = new File(plugin.getDataFolder(), "config.yml");

        // 首次安装：释放 lib JAR 后返回
        if (!configFile.exists()) {
            plugin.extractLibJar();
            return;
        }

        // 语法损坏且无法修复（如 AI 用 #write 写入未转义双引号）时，禁止执行版本迁移/重置，
        // 避免把包含用户数据的配置整份覆盖成默认模板。enforceConfigRepaired 已尝试修复，
        // 这里仍损坏则一律跳过版本检查，保留原文件供人工处理。
        if (!isValidYaml(configFile)) {
            plugin.getLogger().severe("config.yml 语法错误，已跳过版本检查（配置未被重置，请人工检查 config.yml）。");
            return;
        }

        FileConfiguration currentConfig;
        try {
            currentConfig = YamlConfiguration.loadConfiguration(configFile);
        } catch (Exception e) {
            plugin.getLogger().severe("config.yml 格式错误，跳过版本检查: " + e.getMessage());
            return;
        }
        String configVersion = currentConfig.getString("version", "");
        // 旧版本（<= 4.1.1，如 3.x.x）需要把玩家列表文件从 txt 迁移为 runtime 目录下的 JSON 格式
        legacyPlayerListMigrationNeeded = isLegacyPlayerListVersion(configVersion);
        String pluginVersion = plugin.getDescription().getVersion();

        if (!configVersion.equals(pluginVersion)) {
            plugin.getLogger().info("检测到版本更新 (" + configVersion + " -> " + pluginVersion + ")，正在更新配置...");

            // 1. 保存为 config.yml.old
            File oldConfigFile = new File(plugin.getDataFolder(), "config.yml.old");
            try {
                java.nio.file.Files.copy(configFile.toPath(), oldConfigFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                plugin.getLogger().warning("备份旧配置文件失败: " + e.getMessage());
            }

            // 版本更新时强制更新 EULA 和 License
            if (plugin.getEulaManager() != null) {
                plugin.getEulaManager().forceReplaceFiles();
            }

            Map<String, Object> oldValues = new HashMap<>();
            for (String key : currentConfig.getKeys(true)) {
                // 仅迁移具体的配置项值，避免覆盖整个配置节导致新版本增加的默认项丢失
                if (!key.equals("version") && !currentConfig.isConfigurationSection(key)) {
                    oldValues.put(key, currentConfig.get(key));
                }
            }

            // 2. 释放新配置
            configFile.delete();

            plugin.saveDefaultConfig();

            // 3. 把旧配置写入新配置
            FileConfiguration newConfig = YamlConfiguration.loadConfiguration(configFile);
            for (Map.Entry<String, Object> entry : oldValues.entrySet()) {
                if (newConfig.contains(entry.getKey())) {
                    newConfig.set(entry.getKey(), entry.getValue());
                }
            }

            // 迁移旧版 openai.enabled 到新版 provider 字段
            if (oldValues.containsKey("openai.enabled")) {
                boolean openaiWasEnabled = Boolean.parseBoolean(String.valueOf(oldValues.get("openai.enabled")));
                newConfig.set("provider", openaiWasEnabled ? "openai" : "cloudflare");
                plugin.getLogger().info("已迁移旧配置 openai.enabled=" + openaiWasEnabled + " 到 provider=" + (openaiWasEnabled ? "openai" : "cloudflare"));
            }

            // 迁移旧版 token_warning_threshold 到 context_window_warning_threshold
            if (oldValues.containsKey("settings.token_warning_threshold")) {
                Object oldVal = oldValues.get("settings.token_warning_threshold");
                newConfig.set("settings.context_window_warning_threshold", oldVal);
                plugin.getLogger().info("已迁移旧配置 settings.token_warning_threshold=" + oldVal + " 到 settings.context_window_warning_threshold=" + oldVal);
            }

            // 副模型（co-model）与 SMART 风险阈值已移除：压缩、风险评估改由主模型在对话内承担。
            // 新配置不含这些键，上方复制循环自动忽略旧值，这里只留一条丢弃说明。
            boolean droppedCoModel = oldValues.keySet().stream().anyMatch(k -> k.startsWith("co-model") || k.endsWith(".co-model"));
            boolean droppedRiskThreshold = oldValues.containsKey("settings.smart_risk_threshold");
            if (droppedCoModel || droppedRiskThreshold) {
                plugin.getLogger().info("已丢弃已废弃的旧配置项"
                        + (droppedCoModel ? "（副模型 co-model，相关任务改由主模型承担）" : "")
                        + (droppedCoModel && droppedRiskThreshold ? "、" : "")
                        + (droppedRiskThreshold ? "（SMART 风险阈值 smart_risk_threshold，确认与否改由模型自判）" : ""));
            }

            // 迁移旧版 provider 字段（string → object）
            // 旧格式: provider: cloudflare（字符串）  →  新格式: provider: { ai: ..., search: ..., jina: ... }
            // 只有旧 provider 对应的 API Key 被用户自定义过才保留原选择，否则切到 fancy（v4 主推 FancyConsole 密钥管理）
            if (oldValues.containsKey("provider") && !(oldValues.get("provider") instanceof Map)) {
                String oldProvider = String.valueOf(oldValues.get("provider"));
                Object openAiKeyObj = oldValues.get("openai.api_key");
                Object cfKeyObj = oldValues.get("cloudflare.cf_key");
                String oldOpenAiKey = openAiKeyObj instanceof String ? (String) openAiKeyObj : "";
                String oldCfKey = cfKeyObj instanceof String ? (String) cfKeyObj : "";

                // 排除 v3 默认占位符 / 硬编码密钥，判断是否被用户自定义
                boolean isOpenAiCustom = !oldOpenAiKey.isEmpty()
                        && !oldOpenAiKey.equals("your-openai-api-key")
                        && !oldOpenAiKey.startsWith("sk-xxxx");
                boolean isCfCustom = !oldCfKey.isEmpty()
                        && !oldCfKey.equals("maF_cBg4UXnWgTaE8t8tdAq-iGZ5osv6CHxm2nH0")
                        && !oldCfKey.startsWith("cfat_xxxx");

                // 尊重旧版 provider 选择：只在旧 provider 对应的 Key 被自定义时才保留
                String aiProvider;
                if ("openai".equalsIgnoreCase(oldProvider) && isOpenAiCustom) {
                    aiProvider = "openai";
                } else if ("cloudflare".equalsIgnoreCase(oldProvider) && isCfCustom) {
                    aiProvider = "cloudflare";
                } else {
                    aiProvider = "fancy";
                }
                // 重建 provider 段落，避免旧格式字符串残留覆盖默认段落
                newConfig.set("provider", null);
                newConfig.set("provider.ai", aiProvider);
                plugin.getLogger().info("已迁移旧配置 provider=" + oldProvider + " 到 provider.ai=" + aiProvider);
            }
            // 同时确保 provider.search / provider.jina 在新配置中有默认值
            if (!newConfig.contains("provider.search")) newConfig.set("provider.search", "fancy-tavily");
            if (!newConfig.contains("provider.jina")) newConfig.set("provider.jina", "fancy");

            // DeepSeek 一等公民迁移（v4.4.2）：从低版本升上来、AI 提供商为 openai 且端点指向
            // api.deepseek.com 的旧配置，直接转成独立 deepseek 提供商，搜索/网页抓取一并切换，
            // 不询问。放在本块全部旧版 provider 归一化（openai.enabled→provider→provider.ai）之后、
            // save 之前执行，最终结果以此为准。
            if (applyOpenAiToDeepSeekMigration(newConfig, configVersion)) {
                plugin.getLogger().info("已把 openai 提供商（DeepSeek 端点）迁移为独立 deepseek 提供商，"
                        + "搜索与网页抓取同步切换为 DeepSeek 官方 API（原 openai 段保留未动）");
            }

            // 迁移完成后把 version 戳成当前插件版本。
            // 此前 version 保持新模板里的值：一旦发版只抬 plugin.yml 而未同步模板 config.yml
            // （v4.4.3 起即如此），config 版本会永远落后插件版本，导致每次启动都重复迁移，
            // 且模板里没有的用户自定义键每次启动都会被清掉。
            newConfig.set("version", pluginVersion);

            try {
                newConfig.save(configFile);
                // 删除旧的 lib JAR，再释放最新的 ReloadService JAR
            File oldLibJar = new File(plugin.getDataFolder(), "lib/FancyHelperReloadService.jar");
            if (oldLibJar.exists() && !oldLibJar.delete()) {
                // 文件被锁定（ReloadService 仍在运行），延后到它关闭后再操作
                plugin.getLogger().info("无法删除旧 ReloadService JAR（文件被占用），将在延迟后重试...");
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                    waitForReloadServiceDisabled();
                    oldLibJar.delete();
                    plugin.extractLibJar();
                    plugin.getLogger().info("ReloadService JAR 已更新");
                }, 80L);
            } else {
                plugin.extractLibJar();
            }
            plugin.getLogger().info("配置文件更新完成！");
            } catch (IOException e) {
                plugin.getLogger().severe("保存新配置文件时出错: " + e.getMessage());
                plugin.getCloudErrorReport().report(e);
            }

            // 4. 把 config.yml.old 丢进 plugins\FancyHelper\old
            File oldDir = new File(plugin.getDataFolder(), "old");
            if (!oldDir.exists()) {
                oldDir.mkdirs();
            }
            File finalOldFile = new File(oldDir, "config.yml.old");
            if (oldConfigFile.exists()) {
                if (finalOldFile.exists()) {
                    finalOldFile.delete();
                }
                if (oldConfigFile.renameTo(finalOldFile)) {
                    plugin.getLogger().info("旧配置文件已移动至 " + finalOldFile.getPath());
                } else {
                    plugin.getLogger().warning("无法移动旧配置文件到 old 目录。");
                }
            }
        }
    }

    /**
     * DeepSeek 独立提供商迁移的门槛版本：config.yml version 低于此值才参与迁移。
     */
    static final String DEEPSEEK_MIGRATION_VERSION = "4.4.2";

    /**
     * 判断旧配置是否应迁移为独立 DeepSeek 提供商：
     * 配置版本低于门槛版本、AI 提供商为 openai、端点指向 api.deepseek.com，且密钥是用户真实填写的
     * （排除出厂占位符 sk-xxxx）。
     */
    static boolean shouldMigrateOpenAiToDeepSeek(String configVersion, String providerAi, String apiUrl, String apiKey) {
        return "openai".equals(providerAi)
                && apiUrl != null && apiUrl.contains("api.deepseek.com")
                && apiKey != null && !apiKey.isEmpty() && !apiKey.startsWith("sk-xxxx")
                && ToolExecutor.compareVersions(configVersion, DEEPSEEK_MIGRATION_VERSION) < 0;
    }

    /**
     * 执行 openai（DeepSeek 端点）→ 独立 deepseek 提供商迁移：
     * 密钥与模型复制到 deepseek 段（deepseek.api_key 已有值时不覆盖），并把搜索/网页抓取源
     * 一并切换为 deepseek，不询问。原 openai 段保留不动，便于回退。
     *
     * @param cfg              已合入旧值的新版配置（version 键此时是新模板值，不能用它判版本）
     * @param oldConfigVersion 旧配置文件的 version（版本重写前读取的）
     * @return 是否发生了迁移
     */
    static boolean applyOpenAiToDeepSeekMigration(FileConfiguration cfg, String oldConfigVersion) {
        String apiUrl = cfg.getString("openai.api_url", "");
        String apiKey = cfg.getString("openai.api_key", "");
        String model = cfg.getString("openai.model", "");
        if (!shouldMigrateOpenAiToDeepSeek(oldConfigVersion, cfg.getString("provider.ai", ""), apiUrl, apiKey)) {
            return false;
        }
        String existingDsKey = cfg.getString("deepseek.api_key", "");
        // 出厂模板的 deepseek.api_key 是 sk-xxxx 占位符，非空但不是用户值，也要覆盖
        if (existingDsKey.isEmpty() || existingDsKey.startsWith("sk-xxxx")) {
            cfg.set("deepseek.api_key", apiKey);
        }
        if (!model.isEmpty()) {
            cfg.set("deepseek.model", model);
        }
        cfg.set("provider.ai", "deepseek");
        cfg.set("provider.search", "deepseek");
        cfg.set("provider.jina", "deepseek");
        return true;
    }

    /**
     * 等待 ReloadService 插件完全卸载（最长 15 秒），用于确保其 JAR 文件不再被锁定。
     */
    private void waitForReloadServiceDisabled() {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < 15000) {
            org.bukkit.plugin.Plugin reloadService = plugin.getServer().getPluginManager().getPlugin("FancyHelperReloadService");
            if (reloadService == null || !reloadService.isEnabled()) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        plugin.getLogger().warning("等待 ReloadService 关闭超时，将尝试强制释放 JAR");
    }

    public void loadConfig() {
        configLoadFailed = false;
        configLoadError = "";

        // 配置语法网关：启动（构造函数）与运行时重载（FileWatcher 自动重载 / /fancyhelper reload）
        // 都会走到这里。坏配置先尝试定点修复（supplementary_prompt 双引号），失败再用最后已知
        // 良好配置兜底恢复，确保任何加载入口都能先让 config.yml 变得可解析。
        ensureConfigRepaired();

        // 确保存在默认配置并读取
        plugin.saveDefaultConfig();
        try {
            plugin.reloadConfig();
        } catch (Exception e) {
            // 方案 B：尝试自动修复 supplementary_prompt 未转义双引号导致的解析失败
            if (attemptConfigRescue()) {
                try {
                    plugin.reloadConfig();
                } catch (Exception e2) {
                    configLoadFailed = true;
                    configLoadError = e2.getMessage();
                    plugin.getLogger().severe("config.yml 格式错误，自动修复后仍无法加载: " + e2.getMessage());
                    if (config == null) {
                        config = plugin.getConfig();
                    }
                    return;
                }
            } else {
                configLoadFailed = true;
                configLoadError = e.getMessage();
                plugin.getLogger().severe("config.yml 格式错误，无法加载配置文件: " + e.getMessage());
                if (config == null) {
                    // 首次加载失败时，回退到默认空配置
                    config = plugin.getConfig();
                }
                // 保留旧 config 对象不变，避免下游读取到空值产生误导性错误
                return;
            }
        }
        this.config = plugin.getConfig();

        // 方案 A：将 settings.supplementary_prompt 迁移到 runtime/supplementary_prompt.txt 并删除旧字段
        migrateSupplementaryPromptToFile();

        // 清理 config.yml 中可能存在的旧玩家数据（迁移到 playerdata.yml 后）
        if (config.contains("player_tools")) {
            config.set("player_tools", null);
            save();
            plugin.getLogger().info("已从 config.yml 中移除旧的玩家工具权限数据。");
        }

        // 记录本次成功加载的"最后已知良好"配置，供下次解析失败时兜底恢复
        saveLastKnownGood();
    }

    public String getCloudflareCfKey() {
        return config.getString("cloudflare.cf_key", "");
    }

    public String getCloudflareProxyUrl() {
        return withoutFancyHost(config.getString("cloudflare.proxy_url", ""));
    }

    public String getCloudflareModel() {
        return config.getString("cloudflare.model", "@cf/openai/gpt-oss-120b");
    }

    public String getAiModel() {
        return getCloudflareModel();
    }

    /**
     * 获取 OpenAI API URL
     * @return OpenAI API URL
     */
    public String getOpenAiApiUrl() {
        return config.getString("openai.api_url", "https://api.openai.com/v1/chat/completions");
    }

    /**
     * 是否使用 DeepSeek 官方 API 作为 AI 提供商
     */
    public boolean isDeepSeekAi() {
        return "deepseek".equalsIgnoreCase(getProvider());
    }

    /**
     * 获取 DeepSeek API 密钥
     * @return DeepSeek API 密钥
     */
    public String getDeepSeekApiKey() {
        return config.getString("deepseek.api_key", "");
    }

    /**
     * 获取 DeepSeek 模型名称
     * @return 模型名称（当前主模型为 deepseek-flash，deepseek-chat/deepseek-reasoner 已弃用）
     */
    public String getDeepSeekModel() {
        return config.getString("deepseek.model", "deepseek-flash");
    }

    /**
     * 是否使用 DeepSeek 官方 API 作为搜索源
     */
    public boolean isDeepSeekSearch() {
        return "deepseek".equalsIgnoreCase(getSearchProvider());
    }

    /**
     * 获取 DeepSeek 搜索返回条数（1-50）
     * @return 结果条数
     */
    public int getDeepSeekSearchCount() {
        return Math.max(1, Math.min(50, config.getInt("deepseek.search_count", 15)));
    }

    /**
     * DeepSeek 搜索是否携带网页正文（need_content）
     */
    public boolean isDeepSeekSearchNeedContent() {
        return config.getBoolean("deepseek.search_need_content", false);
    }

    /**
     * 网页抓取是否走 DeepSeek Fetch API（provider.jina: deepseek）
     */
    public boolean isFetchSourceDeepSeek() {
        return "deepseek".equalsIgnoreCase(getJinaProvider());
    }

    /**
     * 是否使用 Anthropic Messages 协议作为 AI 提供商
     */
    public boolean isAnthropicAi() {
        return "anthropic".equalsIgnoreCase(getProvider());
    }

    /**
     * 获取 Anthropic API 地址（官方或任意 Anthropic 协议兼容网关）
     * @return 基础地址，端点路径由 LLMClient 自动补全
     */
    public String getAnthropicApiUrl() {
        return config.getString("anthropic.api_url", "https://api.anthropic.com");
    }

    /**
     * 获取 Anthropic API 密钥
     * @return Anthropic API 密钥
     */
    public String getAnthropicApiKey() {
        return config.getString("anthropic.api_key", "");
    }

    /**
     * 获取 Anthropic 模型名称
     * @return 模型名称
     */
    public String getAnthropicModel() {
        return config.getString("anthropic.model", "claude-sonnet-4-5");
    }

    /**
     * 获取 Anthropic 单次响应最大 token 数（协议必填字段）。
     * 钳制到 1024..65536，避免配置为 0/负数或超出常见模型上限时被上游直接拒绝。
     */
    public int getAnthropicMaxTokens() {
        return Math.max(1024, Math.min(65536, config.getInt("anthropic.max_tokens", 8192)));
    }

    /**
     * 通用 OpenAI 兼容端点是否使用 Responses 协议
     */
    public boolean isOpenAiResponsesProtocol() {
        return "responses".equalsIgnoreCase(getOpenAiProtocol());
    }

    /**
     * 获取通用 OpenAI 兼容端点使用的协议。
     * <ul>
     *   <li>{@code chat-completions}：OpenAI Chat Completions（默认，旧配置缺省值，行为与旧版一致）</li>
     *   <li>{@code responses}：OpenAI Responses API（/v1/responses）</li>
     * </ul>
     * 配置缺失或取值非法时一律回退 chat-completions 并告警，保证旧配置零影响。
     */
    public String getOpenAiProtocol() {
        String protocol = config.getString("openai.protocol", "");
        if (protocol == null || protocol.trim().isEmpty()) {
            return "chat-completions";
        }
        String normalized = protocol.trim().toLowerCase();
        if ("chat-completions".equals(normalized) || "responses".equals(normalized)) {
            return normalized;
        }
        plugin.getLogger().warning("[配置] openai.protocol 取值非法: " + protocol + "（仅支持 chat-completions | responses），已回退 chat-completions");
        return "chat-completions";
    }

    /**
     * 获取 Jina Reader 代理地址
     * @return 代理地址（留空则使用默认公共代理）
     */
    public String getJinaProxyUrl() {
        return withoutFancyHost(config.getString("jina.proxy_url", ""));
    }

    /**
     * 获取 OpenAI API 密钥
     * @return OpenAI API 密钥
     */
    public String getOpenAiApiKey() {
        return config.getString("openai.api_key", "");
    }

    /**
     * 获取 OpenAI 模型名称
     * @return OpenAI 模型名称
     */
    public String getOpenAiModel() {
        return config.getString("openai.model", "gpt-4o");
    }

    public int getTimeoutMinutes() {
        return config.getInt("settings.timeout_minutes", 10);
    }

    /**
     * 获取 AI API 请求超时时间（秒）
     * @return 超时时间（秒）
     */
    public int getApiTimeoutSeconds() {
        return config.getInt("settings.api_timeout_seconds", 120);
    }

    public int getContextWindowWarningThreshold() {
        return config.getInt("settings.context_window_warning_threshold", 500);
    }

    /**
     * 获取上下文窗口大小上限
     * @return 上下文窗口大小上限（token数）
     */
    public int getContextWindowLimit() {
        return config.getInt("settings.context_window_limit", 12800);
    }

    public boolean isAutoReportEnabled() {
        return config.getBoolean("settings.auto_report", true);
    }

    /**
     * 获取是否启用统计数据上报（定时上报到 FancyConsole）
     * @return 是否启用
     */
    public boolean isStatsReportEnabled() {
        return FANCY_CONSOLE_ENABLED && config.getBoolean("settings.stats_report", false);
    }

    public boolean isCheckUpdate() {
        return config.getBoolean("settings.check_update", true);
    }

    public boolean isOpUpdateNotify() {
        return config.getBoolean("settings.op_update_notify", true);
    }

    /**
     * 获取是否开启自动升级
     * @return 是否开启自动升级
     */
    public boolean isAutoUpgrade() {
        return config.getBoolean("settings.auto_upgrade", false);
    }

    /**
     * 获取 Skill 主下载源
     */
    public String getSkillPrimaryMirror() {
        return FANCY_CONSOLE_ENABLED ? SKILL_PRIMARY_MIRROR : SKILL_REPO_BASE;
    }

    /**
     * 获取插件版本信息 API 地址
     */
    public String getPluginVersionApi() {
        return PLUGIN_VERSION_API;
    }

    /**
     * 是否需要迁移旧版玩家列表文件（txt -> runtime JSON）
     * @return config.yml 版本 <= 4.1.1（如 3.x.x）时为 true
     */
    public boolean isLegacyPlayerListMigrationNeeded() {
        return legacyPlayerListMigrationNeeded;
    }

    /**
     * 判断配置版本是否为需要迁移玩家列表的旧版本（<= 4.1.1）
     */
    static boolean isLegacyPlayerListVersion(String configVersion) {
        return ToolExecutor.compareVersions(configVersion, "4.1.1") <= 0;
    }

    /**
     * 获取插件 CDN 下载基地址
     */
    public String getPluginCdnBase() {
        return PLUGIN_CDN_BASE;
    }

    /**
     * 获取 Skill 远程仓库地址
     */
    public String getSkillRepoBase() {
        return SKILL_REPO_BASE;
    }

    /**
     * 获取 Skill 下载镜像源（旧 ghproxy 留底）
     */
    public String getSkillUpdateMirror() {
        return SKILL_UPDATE_MIRROR;
    }

    /**
     * 获取防循环检测的连续相似调用阈值
     * @return 连续相似调用阈值
     */
    public int getAntiLoopThresholdCount() {
        return config.getInt("settings.anti_loop.threshold_count", 3);
    }

    /**
     * 获取防循环检测的相似度阈值
     * @return 相似度阈值 (0.0 - 1.0)
     */
    public double getAntiLoopSimilarityThreshold() {
        return config.getDouble("settings.anti_loop.similarity_threshold", 0.8);
    }

    /**
     * 获取单次对话中连续调用工具的最大次数
     * @return 最大连续调用次数
     */
    public int getAntiLoopMaxChainCount() {
        return config.getInt("settings.anti_loop.max_chain_count", 10);
    }

    public List<String> getYoloRiskCommands() {
        return config.getStringList("settings.yolo_risk_commands");
    }

    /**
     * 获取是否在玩家加入时显示公告
     * @return 是否在玩家加入时显示公告
     */
    /**
     * 获取是否启用 Tavily 搜索
     * @return 是否启用
     */
    public boolean isTavilyEnabled() {
        return config.getBoolean("tavily.enabled", false);
    }

    /**
     * 获取 Tavily API 密钥
     * @return API 密钥
     */
    public String getTavilyApiKey() {
        return config.getString("tavily.api_key", "");
    }

    /**
     * 获取 Tavily API 代理地址
     * @return 代理地址（如为空则使用官方地址）
     */
    public String getTavilyProxyUrl() {
        return withoutFancyHost(config.getString("tavily.proxy_url", ""));
    }

    /**
     * 获取 Tavily 搜索结果数量限制
     * @return 结果数量限制（1-10）
     */
    public int getTavilyMaxResults() {
        return config.getInt("tavily.max_results", 5);
    }

    /**
     * 获取 Tavily 是否包含原始内容
     * @return 是否包含原始内容
     */
    public boolean isTavilyIncludeRawContent() {
        return config.getBoolean("tavily.include_raw_content", false);
    }

    /**
     * 获取是否启用 Metaso AI 搜索
     * @return 是否启用
     */
    public boolean isMetasoEnabled() {
        return config.getBoolean("metaso.enabled", false);
    }

    /**
     * 获取 Metaso API 令牌
     * @return API 令牌
     */
    public String getMetasoApiToken() {
        return config.getString("metaso.api_token", "");
    }

    /**
     * 获取 Metaso 模型名称
     * @return 模型名称（fast 或 pro）
     */
    public String getMetasoModel() {
        return config.getString("metaso.model", "fast");
    }

    /**
     * 获取 Metaso 是否启用简洁摘要模式
     * @return 是否启用简洁摘要
     */
    public boolean isMetasoConciseSnippet() {
        return config.getBoolean("metaso.concise_snippet", true);
    }

    /**
     * 获取公告刷新间隔（分钟）
     * @return 刷新间隔
     */
    public int getNoticeRefreshInterval() {
        return config.getInt("notice.refresh_interval", 5);
    }

    /**
     * 获取补充系统提示词
     * @return 补充系统提示词
     */
    public String getSupplementaryPrompt() {
        // 优先读取独立文件（自由文本不存 YAML，规避双引号转义导致的解析失败）
        File promptFile = new File(plugin.getDataFolder(), "runtime/supplementary_prompt.txt");
        if (promptFile.exists()) {
            try {
                return new String(Files.readAllBytes(promptFile.toPath()), StandardCharsets.UTF_8);
            } catch (IOException e) {
                plugin.getLogger().warning("读取 supplementary_prompt.txt 失败: " + e.getMessage());
            }
        }
        // 回退：旧版 config.yml 字段（向后兼容）
        return config.getString("settings.supplementary_prompt", "");
    }

    /**
     * 将 config.yml 中已废弃的 settings.supplementary_prompt 迁移到
     * plugins/FancyHelper/runtime/supplementary_prompt.txt，并从 config.yml 删除该字段。
     * 迁移后 getSupplementaryPrompt() 优先读取该文件，彻底规避 YAML 转义问题。
     */
    private void migrateSupplementaryPromptToFile() {
        if (!config.contains("settings.supplementary_prompt")) {
            return;
        }
        String legacy = config.getString("settings.supplementary_prompt", "");
        if (legacy != null && !legacy.trim().isEmpty()) {
            File runtimeDir = new File(plugin.getDataFolder(), "runtime");
            File promptFile = new File(runtimeDir, "supplementary_prompt.txt");
            try {
                if (!runtimeDir.exists() && !runtimeDir.mkdirs()) {
                    plugin.getLogger().warning("无法创建 runtime 目录，supplementary_prompt 迁移失败，保留 config.yml 旧字段。");
                    return;
                }
                if (!promptFile.exists()) {
                    Files.write(promptFile.toPath(), legacy.getBytes(StandardCharsets.UTF_8));
                    plugin.getLogger().info("已将 supplementary_prompt 迁移到 " + promptFile.getPath());
                }
            } catch (IOException e) {
                plugin.getLogger().warning("迁移 supplementary_prompt 失败，保留 config.yml 旧字段: " + e.getMessage());
                return;
            }
        }
        config.set("settings.supplementary_prompt", null);
        save();
        plugin.getLogger().info("已从 config.yml 移除旧的 supplementary_prompt 字段。");
    }

    /**
     * 启动时预检 config.yml：若语法损坏则先尝试自动修复，再进入版本检查/加载。
     * 不能依赖 Bukkit 的 reloadConfig()/loadConfiguration() 抛异常——它们会在内部吞掉解析错误
     * 并返回空配置（Paper 1.21+ 实测如此），导致调用方把坏配置误判为"空版本"而整份重置。
     * 因此这里改用会真正抛异常的 YamlConfiguration.load(Reader) 自行判断。
     */
    private void ensureConfigRepaired() {
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        if (!configFile.exists()) return;
        if (isValidYaml(configFile)) return; // 语法正常，无需处理

        // 第一层：定点修复（repairSupplementaryPromptLine 只处理 supplementary_prompt 双引号场景）
        if (attemptConfigRescue()) {
            plugin.getLogger().info("config.yml 语法错误已自动修复。");
            return;
        }
        // 第二层：兜底恢复（任何未知损坏 → 用最后已知良好配置覆盖，先备份坏文件）
        if (restoreLastKnownGood(configFile)) {
            plugin.getLogger().info("config.yml 损坏，已从最后已知良好配置恢复。");
            return;
        }
        plugin.getLogger().severe("config.yml 语法错误且无法自动修复，请人工检查 config.yml。");
    }

    /**
     * 用会真正抛异常的加载路径判断 config.yml 是否为合法 YAML。
     * @return true 表示可正常解析；false 表示语法损坏
     */
    private boolean isValidYaml(File configFile) {
        try {
            String raw = new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
            YamlConfiguration yc = new YamlConfiguration();
            yc.load(new StringReader(raw));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 将本次成功加载的 config.yml 快照到 runtime/config.yml.lastgood，
     * 供下次配置损坏时兜底恢复。仅当当前文件为合法 YAML 时才保存，
     * 避免把坏配置覆盖掉之前的好快照。
     */
    private void saveLastKnownGood() {
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        if (!configFile.exists() || !isValidYaml(configFile)) return;
        try {
            File runtimeDir = new File(plugin.getDataFolder(), "runtime");
            if (!runtimeDir.exists()) runtimeDir.mkdirs();
            File lastGood = new File(runtimeDir, "config.yml.lastgood");
            Files.copy(configFile.toPath(), lastGood.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            plugin.getLogger().warning("保存最后已知良好配置失败: " + e.getMessage());
        }
    }

    /**
     * 用最后已知良好配置覆盖坏 config.yml（先备份当前坏文件）。
     * 用于定点修复（repairSupplementaryPromptLine）无法处理的未知损坏。
     * @return true 表示已恢复
     */
    private boolean restoreLastKnownGood(File configFile) {
        File lastGood = new File(new File(plugin.getDataFolder(), "runtime"), "config.yml.lastgood");
        if (!lastGood.exists()) return false;
        try {
            File backup = new File(plugin.getDataFolder(), "config.yml.broken-" + System.currentTimeMillis());
            Files.copy(configFile.toPath(), backup.toPath());
            Files.copy(lastGood.toPath(), configFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            plugin.getLogger().warning("config.yml 无法自动修复，已用最后已知良好配置覆盖（当前损坏文件备份为 " + backup.getName() + "）。");
            return true;
        } catch (IOException e) {
            plugin.getLogger().warning("恢复最后已知良好配置失败: " + e.getMessage());
            return false;
        }
    }

    /**
     * 尝试自动修复 config.yml：当 supplementary_prompt 以双引号包裹且内部含未转义双引号时，
     * SnakeYAML 会解析失败。此处将值改写为单引号包裹（内部单引号翻倍转义），修复后重新加载。
     *
     * @return true 表示已修复并写回文件；false 表示无需修复或无法修复
     */
    private boolean attemptConfigRescue() {
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        if (!configFile.exists()) return false;
        try {
            String raw = new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
            String repaired = repairSupplementaryPromptLine(raw);
            if (repaired == null) return false;

            File backup = new File(plugin.getDataFolder(), "config.yml.broken-" + System.currentTimeMillis());
            try {
                Files.copy(configFile.toPath(), backup.toPath());
            } catch (IOException ignored) {
                // 备份失败不阻断修复
            }
            Files.write(configFile.toPath(), repaired.getBytes(StandardCharsets.UTF_8));
            plugin.getLogger().warning("检测到 config.yml 的 supplementary_prompt 存在未转义双引号，已自动修复（原文件备份为 " + backup.getName() + "）。");
            return true;
        } catch (IOException e) {
            plugin.getLogger().warning("自动修复 config.yml 失败: " + e.getMessage());
            return false;
        }
    }

    /**
     * 将 supplementary_prompt 的双引号标量改写为单引号标量（仅当值以双引号开头时处理）。
     * 返回 null 表示没有需要修复的行。
     */
    private String repairSupplementaryPromptLine(String raw) {
        String[] lines = raw.split("\n", -1);
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (!trimmed.startsWith("supplementary_prompt:")) continue;

            int colonIdx = line.indexOf(':');
            String value = line.substring(colonIdx + 1).trim();
            if (!value.startsWith("\"")) continue; // 仅处理双引号标量被破坏的场景

            // 去掉首尾双引号（未转义的双引号已破坏原值，此处尽力还原为单引号包裹）
            String inner;
            if (value.length() >= 2 && value.endsWith("\"")) {
                inner = value.substring(1, value.length() - 1);
            } else {
                inner = value.substring(1);
            }
            // 保留前导缩进
            int indentLen = 0;
            while (indentLen < line.length() && (line.charAt(indentLen) == ' ' || line.charAt(indentLen) == '\t')) indentLen++;
            String indent = line.substring(0, indentLen);
            String escaped = inner.replace("'", "''");
            lines[i] = indent + "supplementary_prompt: '" + escaped + "'";
            changed = true;
        }
        return changed ? String.join("\n", lines) : null;
    }

    /**
     * 获取是否启用调试模式
     * @return 是否启用调试模式
     */
    public boolean isDebug() {
        return config.getBoolean("settings.debug", false);
    }

    /**
     * 获取插件显示语言（en-us | zh-cn | lzh-cn）
     * 非法值或缺失时回退到 zh-cn。
     *
     * @return 语言代码
     */
    public String getLanguage() {
        String lang = config.getString("settings.language", "zh-cn");
        if (lang == null) {
            return "zh-cn";
        }
        String lower = lang.trim().toLowerCase();
        if ("en-us".equals(lower) || "zh-cn".equals(lower) || "lzh-cn".equals(lower)) {
            return lower;
        }
        return "zh-cn";
    }

    /**
     * 获取日志保留天数
     * @return 日志保留天数
     */
    public int getLogRetentionDays() {
        return config.getInt("settings.log_retention_days", 15);
    }

    /**
     * 获取是否启用猫娘模式
     * @return 是否启用猫娘模式
     */
    public boolean isMeowEnabled() {
        return config.getBoolean("settings.meow", false);
    }

    /**
     * 获取是否启用流式输出（全局配置默认值）
     * @return 是否启用流式输出
     */
    public boolean isStreamingEnabled() {
        return config.getBoolean("settings.streaming", true);
    }

    /**
     * 获取玩家个人的流式输出设置
     * @param player 玩家
     * @return 玩家是否启用了流式输出（如未设置过则返回全局默认值）
     */
    public boolean isPlayerStreamingEnabled(Player player) {
        String path = player.getUniqueId() + ".streaming";
        if (playerData.contains(path)) {
            return playerData.getBoolean(path);
        }
        return isStreamingEnabled();
    }

    /**
     * 设置玩家个人的流式输出
     * @param player 玩家
     * @param enabled 是否启用
     */
    public void setPlayerStreamingEnabled(Player player, boolean enabled) {
        String path = player.getUniqueId() + ".streaming";
        playerData.set(path, enabled);
        savePlayerData();
    }

    /**
     * 获取玩家数据配置对象
     * @return FileConfiguration
     */
    public FileConfiguration getPlayerData() {
        return playerData;
    }

    public boolean isToolEnabled(String tool) {
        return config.getBoolean("tools." + tool, false);
    }

    public void setToolEnabled(String tool, boolean enabled) {
        config.set("tools." + tool, enabled);
        save();
    }

    /**
     * 通用单键写入并立即落盘（初始化向导等运行时改配置场景）。
     * 只写具体键、不触碰 version，避免触发版本迁移重写。
     */
    public void set(String path, Object value) {
        config.set(path, value);
        save();
    }

    /**
     * 网页抓取是否开启（provider.jina: none 表示用户显式关闭）。
     * 此前 none 仅影响提示文案，现作为真实开关（ToolExecutor webfetch 门控读取）。
     */
    public boolean isWebFetchEnabled() {
        return !"none".equalsIgnoreCase(getJinaProvider());
    }

    public boolean isPlayerToolEnabled(org.bukkit.entity.Player player, String tool) {
        String uuid = player.getUniqueId().toString();
        String lower = tool.toLowerCase();

        // 映射到 read/write 两大权限组
        String group = switch (lower) {
            case "ls", "read" -> "read";
            case "edit", "write" -> "write";
            default -> lower;
        };

        // write 权限隐含 read
        if ("read".equals(group) && playerData.getBoolean(uuid + ".write", false)) {
            return true;
        }

        // 检查组权限
        if (playerData.getBoolean(uuid + "." + group, false)) return true;

        // 旧版兼容：检查独立工具条目
        return playerData.getBoolean(uuid + "." + lower, false);
    }

    public void setPlayerToolEnabled(org.bukkit.entity.Player player, String tool, boolean enabled) {
        String uuid = player.getUniqueId().toString();
        String lower = tool.toLowerCase();

        // 映射到 read/write 两大权限组
        String group = switch (lower) {
            case "ls", "read" -> "read";
            case "edit", "write" -> "write";
            default -> lower;
        };

        if ("write".equals(group) && enabled) {
            // write 同时授予 read
            playerData.set(uuid + ".read", true);
        }

        playerData.set(uuid + "." + group, enabled);
        savePlayerData();
    }

    public String getPlayerDisplayPosition(org.bukkit.entity.Player player) {
        String path = player.getUniqueId() + ".display_position";
        return playerData.getString(path, "actionbar");
    }

    public void setPlayerDisplayPosition(org.bukkit.entity.Player player, String position) {
        String path = player.getUniqueId() + ".display_position";
        playerData.set(path, position);
        savePlayerData();
    }

    // ========== 声音反馈配置 ==========

    public boolean isSoundEnabled() {
        return config.getBoolean("sounds.enabled", true);
    }

    // ============================================================
    // 服务器级记忆（Server Memory）配置
    // ============================================================

    /**
     * 是否启用服务器级记忆
     */
    public boolean isServerMemoryEnabled() {
        return config.getBoolean("settings.memory.enabled", true);
    }

    /**
     * 是否启用原生函数调用（Native Tool Calling）。
     * 开启后 AI 通过 API 结构化工具调用触发工具，而非"#工具名"文本。
     * 默认关闭，保持原有文本标记协议不变。
     */
    public boolean isNativeToolCallingEnabled() {
        return config.getBoolean("settings.native_tool_calling", false);
    }

    /**
     * 获取服务器记忆总数上限，超出后自动淘汰最久未使用的条目
     */
    public int getServerMemoryMaxEntries() {
        return config.getInt("settings.memory.max_entries", 100);
    }

    /**
     * 获取每轮 prompt 注入的最相关条数（Top-K），0 表示关闭注入
     */
    public int getServerMemoryInjectTopK() {
        return config.getInt("settings.memory.inject_top_k", 4);
    }

    /**
     * 获取注入的最低相关分（关键词命中次数），低于此分的记忆不注入
     */
    public int getServerMemoryMinRelevance() {
        return config.getInt("settings.memory.min_relevance", 1);
    }

    public String getSoundAiComplete() {
        return config.getString("sounds.ai_complete", "block.note_block.hat");
    }

    public String getSoundAiError() {
        return config.getString("sounds.ai_error", "block.note_block.bass");
    }

    public String getSoundCliEnter() {
        return config.getString("sounds.cli_enter", "block.note_block.chime");
    }

    public String getSoundCliExit() {
        return config.getString("sounds.cli_exit", "block.note_block.bell");
    }

    public String getSoundUserInput() {
        return config.getString("sounds.user_input", "block.wooden_button.click_on");
    }

    public boolean isPlayerSoundDisabled(java.util.UUID uuid) {
        return playerData.getBoolean("sound_disabled." + uuid.toString(), false);
    }

    public void setPlayerSoundDisabled(java.util.UUID uuid, boolean disabled) {
        playerData.set("sound_disabled." + uuid.toString(), disabled);
        savePlayerData();
    }

    // ========== MCP Client 配置 ==========

    public boolean isMcpClientEnabled() {
        return config.getBoolean("mcp.client.enabled", false);
    }

    public int getMcpClientCallTimeout() {
        return config.getInt("mcp.client.call_timeout", 30);
    }

    public int getMcpClientConnectTimeout() {
        return config.getInt("mcp.client.connect_timeout", 10);
    }

    public int getMcpClientReconnectInterval() {
        return config.getInt("mcp.client.reconnect_interval", 5);
    }

    public List<Map<?, ?>> getMcpClientServers() {
        List<?> list = config.getList("mcp.client.servers");
        if (list == null) return null;
        List<Map<?, ?>> result = new java.util.ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map) {
                result.add((Map<?, ?>) item);
            }
        }
        return result;
    }

    public boolean isConfigLoadFailed() {
        return configLoadFailed;
    }

    public String getConfigLoadError() {
        return configLoadError;
    }

    public void save() {
        try {
            config.save(new File(plugin.getDataFolder(), "config.yml"));
        } catch (IOException e) {
            plugin.getLogger().warning("无法保存配置: " + e.getMessage());
        }
    }
}
