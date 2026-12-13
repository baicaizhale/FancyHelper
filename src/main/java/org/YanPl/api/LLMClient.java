package org.YanPl.api;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.YanPl.FancyHelper;
import org.YanPl.model.AIResponse;
import org.YanPl.model.DialogueSession;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * LLM API 客户端
 * 支持 CloudFlare AI、OpenAI 兼容 API 等多种 provider
 * 负责构建请求、解析响应，以及管理 HttpClient 的生命周期
 */
public class LLMClient {
    private static final String ACCOUNTS_URL = "https://api.cloudflare.com/client/v4/accounts";
    
    private final FancyHelper plugin;
    private final HttpClient httpClient;
    private final Gson gson = new Gson();
    private final ResponseParser responseParser = new ResponseParser();
    private String cachedAccountId = null;
    private BiConsumer<Integer, String> retryCallback = null;

    public LLMClient(FancyHelper plugin) {
        this.plugin = plugin;
        int timeoutSeconds = plugin.getConfigManager().getApiTimeoutSeconds();
        // connectTimeout 只覆盖 TCP 连接阶段；直连端点被丢包过滤时靠它尽快触发 CF 回退，
        // 因此收敛到 20s（响应级超时仍由每个请求的 timeout() 控制，不受影响）。
        // trust() 附加组合信任：默认 CA ∪ 直连自签证书 SPKI 锁定。
        this.httpClient = FancyDirect.trust(HttpClient.newBuilder())
                .connectTimeout(Duration.ofSeconds(Math.min(timeoutSeconds, 20)))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .version(HttpClient.Version.HTTP_1_1) // 强制使用 HTTP/1.1 以避免某些 API (如阿里云) 的 HTTP/2 EOF 错误
                .build();
    }

    public HttpClient getHttpClient() {
        return httpClient;
    }

    /**
     * 设置重试回调函数
     * @param callback 当发生重试时的回调，参数1为HTTP状态码，参数2为重试提示消息
     */
    public void setRetryCallback(BiConsumer<Integer, String> callback) {
        this.retryCallback = callback;
    }

    /**
     * 清除重试回调函数
     */
    public void clearRetryCallback() {
        this.retryCallback = null;
    }

    /**
     * 检查配置文件是否加载成功，若加载失败则提前抛出明确错误，
     * 避免下游因配置项取到默认空值而产生误导性报错（如 "请设置 API Key" 而实际是 config.yml 格式错误）。
     */
    private void checkConfigLoaded() throws IOException {
        if (plugin.getConfigManager().isConfigLoadFailed()) {
            throw new IOException("§zFancyHelper§b§r §7> §fconfig.yml 格式错误，无法加载配置文件，请检查控制台输出。");
        }
    }

    /**
     * 是否属于值得重试的偶发链路错误（JDK 在连接被对端悄悄关闭等情况下抛出的消息）。
     */
    static boolean isTransientNetworkError(String errorMsg) {
        if (errorMsg == null) {
            return false;
        }
        return errorMsg.contains("header parser received no bytes")
                || errorMsg.contains("Connection reset")
                || errorMsg.contains("EOF reached")
                // TLS 握手阶段被对端/中间设备掐断（JDK 12+ 的 SSLHandshakeException 文案）：
                // 此时请求还没发出去，重发是安全的。此前不重试，一次握手抖动就整轮失败并上报崩溃
                || errorMsg.contains("Remote host terminated the handshake");
    }

    /**
     * 发送 HTTP 请求并带有重试机制
     * 解决 java.io.IOException: HTTP/1.1 header parser received no bytes 等偶发性网络问题
     */
    private HttpResponse<String> sendWithRetry(HttpRequest request) throws IOException, InterruptedException {
        try {
            return sendWithRetryLoop(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            return retryViaCfIfDirect(request, e, HttpResponse.BodyHandlers.ofString());
        }
    }

    /**
     * 发送流式 HTTP 请求并带有重试机制（与 sendWithRetry 相同的偶发网络错误判定）。
     * 流式/SSE 请求此前直接 httpClient.send，遇到 "header parser received no bytes" /
     * Connection reset / EOF reached 等偶发错误会直接失败给玩家；此处统一重试，
     * 降低 FancyConsole 链路偶发断连的影响。注意：仅在 send 阶段重试（此时尚未开始
     * processStream，onErrorCallback 未触发，重试是安全的）。
     */
    private <T> HttpResponse<T> sendWithRetryStream(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        try {
            return sendWithRetryLoop(request, handler);
        } catch (IOException e) {
            return retryViaCfIfDirect(request, e, handler);
        }
    }

    /**
     * 直连端点（FancyDirect）链路级失败时，改用 CF 隧道地址原样重发一次。
     * 非直连请求或非链路级错误（如读超时，响应可能已产生，重发有重复计费风险）原样抛出。
     */
    private <T> HttpResponse<T> retryViaCfIfDirect(HttpRequest request, IOException cause,
                                                   HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        HttpRequest cfRequest = FancyDirect.fallbackRequest(request, cause);
        if (cfRequest == null) {
            throw cause;
        }
        plugin.getLogger().warning("[FancyDirect] 直连链路失败，本次回退 CF 隧道: " + cause.getMessage());
        return sendWithRetryLoop(cfRequest, handler);
    }

    private <T> HttpResponse<T> sendWithRetryLoop(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        int maxRetries = 3;
        for (int i = 0; i < maxRetries; i++) {
            try {
                return httpClient.send(request, handler);
            } catch (IOException e) {
                String errorMsg = e.getMessage();
                // 常见的偶发性网络错误，值得重试
                if (isTransientNetworkError(errorMsg)) {

                    plugin.getLogger().warning("[ReTry] 网络请求失败 (尝试 " + (i + 1) + "/" + maxRetries + "): " + errorMsg + "，正在重试...");
                    if (i < maxRetries - 1) {
                        Thread.sleep(500 * (i + 1)); // 指数退避
                        continue;
                    }
                }
                throw e; // 达到最大重试次数或非偶发性错误，抛出异常
            }
        }
        // 理论上不会到达这里，除非 maxRetries <= 0
        throw new IOException("请求失败：超过最大重试次数");
    }

    public void shutdown() {
        // Java 标准库的 HttpClient 不需要显式关闭
        // 它使用系统默认的 executor，会随 JVM 退出而终止
        plugin.getLogger().info("[LLMClient] HTTP 客户端已完成关闭（java.net.http.HttpClient 无需特殊操作）。");
    }

    /**
     * 记录交互日志到文件
     * 记录完整的请求和响应内容（排除 API Key，格式化 JSON）
     */
    private void logInteraction(DialogueSession session, String requestBody, String responseBody) {
        try {
            logRequestFormatted(session, requestBody);

            // 记录响应内容
            StringBuilder responseSb = new StringBuilder();
            try {
                JsonElement respEl = gson.fromJson(responseBody, JsonElement.class);
                if (respEl.isJsonObject()) {
                    JsonObject respObj = respEl.getAsJsonObject();
                    
                    // 记录响应内容
                    if (respObj.has("choices") && respObj.get("choices").isJsonArray()) {
                        JsonArray choices = respObj.get("choices").getAsJsonArray();
                        if (!choices.isEmpty()) {
                            JsonObject choice = choices.get(0).getAsJsonObject();
                            if (choice.has("message") && choice.get("message").isJsonObject()) {
                                JsonObject message = choice.get("message").getAsJsonObject();
                                if (message.has("content")) {
                                    String content = message.get("content").getAsString();
                                    responseSb.append(content).append("\n");
                                }
                            }
                            if (choice.has("finish_reason")) {
                                responseSb.append("\nFinish Reason: ").append(choice.get("finish_reason").getAsString()).append("\n");
                            }
                        }
                    }
                    
                    // 记录 token 使用情况
                    if (respObj.has("usage") && respObj.get("usage").isJsonObject()) {
                        JsonObject usage = respObj.get("usage").getAsJsonObject();
                        responseSb.append("\nToken Usage: ");
                        if (usage.has("prompt_tokens")) {
                            responseSb.append("prompt=").append(usage.get("prompt_tokens").getAsInt());
                        }
                        if (usage.has("completion_tokens")) {
                            responseSb.append(", completion=").append(usage.get("completion_tokens").getAsInt());
                        }
                        if (usage.has("total_tokens")) {
                            responseSb.append(", total=").append(usage.get("total_tokens").getAsInt());
                        }
                        // 上下文缓存命中统计（DeepSeek 等返回 prompt_cache_hit_tokens / prompt_cache_miss_tokens）
                        if (usage.has("prompt_cache_hit_tokens") || usage.has("prompt_cache_miss_tokens")) {
                            long cacheHit = usage.has("prompt_cache_hit_tokens") ? usage.get("prompt_cache_hit_tokens").getAsLong() : 0;
                            long cacheMiss = usage.has("prompt_cache_miss_tokens") ? usage.get("prompt_cache_miss_tokens").getAsLong() : 0;
                            long total = cacheHit + cacheMiss;
                            long pct = total > 0 ? cacheHit * 100 / total : 0;
                            responseSb.append(", cache_hit=").append(cacheHit).append(" (").append(pct).append("%), cache_miss=").append(cacheMiss);
                        }
                        responseSb.append("\n");
                    }
                }
            } catch (Exception e) {
                responseSb.append("Raw Response:\n").append(responseBody).append("\n");
            }
            session.logAIResponse(responseSb.toString());
            
        } catch (Exception e) {
            // 异常回退 - 使用原始方法记录
            session.appendLog("AI_RAW_DEBUG", "Request:\n" + requestBody + "\n\nResponse:\n" + responseBody);
        }
    }


    /**
     * 解析请求 JSON 并格式化写入日志（流式和非流式共用）。
     * 只记录本次新增的消息，更新 lastLoggedMessageCount。
     */
    private void logRequestFormatted(DialogueSession session, String requestBody) {
        StringBuilder sb = new StringBuilder();
        try {
            JsonElement reqEl = gson.fromJson(requestBody, JsonElement.class);
            if (reqEl.isJsonObject()) {
                JsonObject reqObj = reqEl.getAsJsonObject();
                if (reqObj.has("model")) {
                    sb.append("Model: ").append(reqObj.get("model").getAsString()).append("\n\n");
                }
                // 支持 "messages" (OpenAI) 和 "input" (CloudFlare Responses API)
                String msgKey = reqObj.has("messages") ? "messages" : "input";
                if (reqObj.has(msgKey) && reqObj.get(msgKey).isJsonArray()) {
                    JsonArray messages = reqObj.get(msgKey).getAsJsonArray();
                    int lastLoggedCount = session.getLastLoggedMessageCount();
                    int newMessageCount = messages.size() - lastLoggedCount;
                    if (newMessageCount > 0) {
                        sb.append("New Messages (").append(newMessageCount).append(" items):\n");
                        for (int i = lastLoggedCount; i < messages.size(); i++) {
                            JsonObject msg = messages.get(i).getAsJsonObject();
                            if (msg.has("role") && msg.has("content")) {
                                String role = msg.get("role").getAsString();
                                String content = msg.get("content").getAsString();
                                if ("system".equals(role)) {
                                    session.logSystemPrompt(content);
                                } else {
                                    sb.append("\n[").append(role.toUpperCase()).append("]:\n");
                                    sb.append(content).append("\n");
                                }
                            }
                        }
                        session.setLastLoggedMessageCount(messages.size());
                    } else {
                        sb.append("No new messages (all already logged)\n");
                    }
                }
                if (reqObj.has("max_tokens")) {
                    sb.append("\nMax Tokens: ").append(reqObj.get("max_tokens").getAsInt()).append("\n");
                }
                if (reqObj.has("temperature")) {
                    sb.append("Temperature: ").append(reqObj.get("temperature").getAsDouble()).append("\n");
                }
            }
        } catch (Exception e) {
            sb.append("Raw Request:\n").append(requestBody).append("\n");
        }
        session.logAIRequest(sb.toString());
    }

    /** 动态尾部标记：附加过一次后不再重复追加（重试场景），保证消息字节稳定 */
    private static final String DYNAMIC_TAIL_MARKER = "[System Info]";

    /**
     * 构建动态尾部内容：玩家名 + 当前时间 + 上次工具报错。
     * 这些内容每次请求都可能变，不能放进 system 前缀（会把其后整段历史的上下文缓存作废）。
     */
    private String buildDynamicTail(org.bukkit.entity.Player player) {
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n[System Info]\n");
        sb.append("Player: ").append(player.getName()).append("\n");
        sb.append("Current Time: ").append(java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))).append("\n");
        String lastError = plugin.getCliManager().getLastError(player.getUniqueId());
        if (lastError != null && !lastError.isEmpty()) {
            sb.append("\n[Last Action Error]\nYour last tool call failed: ").append(lastError)
              .append("\nCorrect your format in the next attempt.\n");
        }
        return sb.toString();
    }

    /**
     * 把动态尾部追加到最后一条 user 消息尾部并写回历史。
     * 每次请求之间必有新消息入历史，因此上次附加过的消息不会再是最后一条；
     * 唯一例外是失败重试（无新消息），靠 marker 查重跳过（查重与追加在会话锁内原子完成）。
     * 服务器记忆同样每次请求都可能变（按当前消息做相关性筛选），一并挂到尾部，
     * 不再放进 system 前缀（会把其后整段历史的上下文缓存作废）。
     */
    private void attachDynamicTail(org.bukkit.entity.Player player, DialogueSession session) {
        if (player == null) return;
        // 记忆相关性查询取拼接前的最后一条 user 消息内容，避免把尾部自身算进查询
        String memoryQuery = "";
        List<DialogueSession.Message> history = session.getHistory();
        if (!history.isEmpty()) {
            DialogueSession.Message last = history.get(history.size() - 1);
            if (last != null && "user".equalsIgnoreCase(last.getRole()) && last.getContent() != null) {
                memoryQuery = last.getContent();
            }
        }
        String tail = buildDynamicTail(player);
        // Plan Mode 的 system 提示词本就不含服务器记忆，保持原有行为
        if (session.getMode() != DialogueSession.Mode.PLAN) {
            tail += plugin.getCliManager().getPromptManager().buildServerMemoryBlock(memoryQuery);
        }
        session.appendToLastUserMessage(DYNAMIC_TAIL_MARKER, tail);
    }

    /**
     * 构建消息数组（OpenAI 和 CloudFlare API 通用）
     * @param systemPrompts 多条独立 system 消息内容（按稳定度排列，静态在前、动态在后，利于前缀缓存命中）。
     *                      空列表或全空元素时回退到默认提示。
     * @param includeReasoningContent true 时把 assistant 消息的思考链作为 reasoning_content 回传。
     *                      DeepSeek V4 思考模式要求：带 tools 的请求必须逐字回传上一轮 reasoning_content，
     *                      否则返回 400。仅 OpenAI 直连路径开启，其他提供商未验证兼容性。
     *                      没有思考链的 assistant 消息（问候语等）按需补空串占位，且每一轮都保留，
     *                      保证各轮出站消息序列一致（上下文缓存前缀不被打断）。
     */
    private JsonArray buildMessagesArray(org.bukkit.entity.Player player, DialogueSession session,
                                         List<String> systemPrompts, boolean includeReasoningContent) {
        // 先把动态信息挂到队尾，再拼数组
        attachDynamicTail(player, session);

        JsonArray messagesArray = new JsonArray();

        boolean addedAnySystem = false;
        if (systemPrompts != null) {
            for (String part : systemPrompts) {
                if (part == null) continue;
                String trimmed = part.trim();
                if (trimmed.isEmpty()) continue;
                JsonObject systemMsg = new JsonObject();
                systemMsg.addProperty("role", "system");
                systemMsg.addProperty("content", trimmed);
                messagesArray.add(systemMsg);
                addedAnySystem = true;
            }
        }
        if (!addedAnySystem) {
            JsonObject systemMsg = new JsonObject();
            systemMsg.addProperty("role", "system");
            systemMsg.addProperty("content", "你是一个得力的助手。");
            messagesArray.add(systemMsg);
            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[AI 请求] System Prompt 为空，已使用默认提示");
            }
        } else if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 已添加 " + messagesArray.size() + " 条 System Prompt 消息");
            // 打印每条 system 消息的指纹（内容 hashCode），用于排查缓存命中率：同一会话内指纹应逐条稳定
            for (int i = 0; i < messagesArray.size(); i++) {
                String content = messagesArray.get(i).getAsJsonObject().get("content").getAsString();
                plugin.getLogger().info("[AI 请求] system[" + i + "] 长度=" + content.length() + " 指纹=" + content.hashCode());
            }
        }

        List<DialogueSession.Message> historyCopy = new ArrayList<>(session.getHistory());
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 正在处理 " + historyCopy.size() + " 条历史消息");
        }

        // 部分严格网关校验 "system 只能是第一条且后面必须跟 user"（如 reka-flash 上游）。
        // 多条 system 消息同样适用：最后一条 system 后面必须紧跟 user。
        // 进入 CLI 时的欢迎语以 assistant 角色入历史（前面没有 user），会生成 [system..., assistant, ...]
        // 的非法序列。若最后一条 system 后首条历史不是 user，垫一条 user 占位兜底（不写回 history）。
        if (!historyCopy.isEmpty()) {
            String firstRole = historyCopy.get(0).getRole();
            // 压缩摘要出站时以 user 角色发出（见下方过滤段），不需要垫占位
            if (firstRole != null && !"user".equalsIgnoreCase(firstRole.trim())
                    && !DialogueSession.ROLE_COMPACT_SUMMARY.equalsIgnoreCase(firstRole.trim())) {
                JsonObject placeholder = new JsonObject();
                placeholder.addProperty("role", "user");
                placeholder.addProperty("content", "Continue");
                messagesArray.add(placeholder);
                if (plugin.getConfigManager().isDebug()) {
                    plugin.getLogger().info("[AI 请求] system 后首条消息非 user（" + firstRole.trim() + "），已垫 user 占位消息");
                }
            }
        }

        // 思考链占位：合成 assistant 消息（进入 CLI 的问候语、Plan Mode 通知）没有思考链。
        // 官方 DeepSeek 思考模式要求回传 reasoning_content（带原生 tool_calls 的轮次缺失会 400），
        // 实测空串占位同样被接受；通用 OpenAI 兼容端点只在本次请求已带真实思考链时才补占位，
        // 避免给不认该字段的网关凭空多出一个字段。
        boolean padReasoningContent = includeReasoningContent
                && (plugin.getConfigManager().isDeepSeekAi()
                    || historyCopy.stream().anyMatch(h -> "assistant".equalsIgnoreCase(h.getRole())
                        && h.getThought() != null && !h.getThought().trim().isEmpty()));

        for (DialogueSession.Message msg : historyCopy) {
            String content = msg.getContent();
            String role = msg.getRole();

            if (content == null || role == null) {
                if (plugin.getConfigManager().isDebug()) {
                    plugin.getLogger().info("[AI 请求] 已跳过内容或角色为空的消息 (Role: " + role + ")");
                }
                continue;
            }

            content = content.trim();
            role = role.trim();

            if (content.isEmpty() || role.isEmpty()) {
                if (plugin.getConfigManager().isDebug()) {
                    plugin.getLogger().info("[AI 请求] 已跳过修整后为空的消息 (Role: " + role + ")");
                }
                continue;
            }

            boolean isCompactSummary = DialogueSession.ROLE_COMPACT_SUMMARY.equalsIgnoreCase(role);
            if ("system".equalsIgnoreCase(role) && !isCompactSummary) {
                if (plugin.getConfigManager().isDebug()) {
                    plugin.getLogger().info("[AI 请求] 跳过重复的 system 消息");
                }
                continue;
            }

            JsonObject m = new JsonObject();
            if (isCompactSummary) {
                // 压缩摘要出站：此前摘要以 system 角色入档后被上面的过滤整条跳过，
                // 模型从未收到过摘要（压缩等于白做）。以 user 角色、带说明包装发出，
                // 同时规避"system 只能是第一条且必须紧跟 user"的严格网关（reka-flash 等）。
                m.addProperty("role", "user");
                m.addProperty("content", "[系统提示] 以下是本次会话较早对话的压缩摘要（系统自动生成），"
                        + "供你保持上下文连续性：\n" + content);
            } else {
                m.addProperty("role", role);
                m.addProperty("content", content);
            }
            if (includeReasoningContent && "assistant".equalsIgnoreCase(role)) {
                String thought = msg.getThought();
                if (thought != null && !thought.trim().isEmpty()) {
                    m.addProperty("reasoning_content", thought);
                } else if (padReasoningContent) {
                    m.addProperty("reasoning_content", "");
                }
            }
            messagesArray.add(m);
        }

        // 合成 assistant 消息每一轮都原样保留，不再摘除。此前只摘"末尾无思考链的那条"，
        // 结果首轮出站是 [.., Continue, 用户消息]，后续轮次变成 [.., Continue, 欢迎语, 用户消息, ..]：
        // 两轮前缀不一致，第二轮只能命中 system 部分（真实 API 实测丢 2 个缓存块，即 256 token）。
        // 上游对"无思考链的纯文本 assistant"已不再返回 400；仍要求该字段的场景由上面的占位兜底。

        // 自动匹配技能的全文挂到当次请求最后一条 user 消息尾部（只影响本次请求，不写回历史）。
        // 位于历史之后：内容每轮变化也只占用本就新增的尾部，不会打断其前的上下文缓存。
        String pendingSkillContext = session.getPendingSkillContext();
        if (pendingSkillContext != null) {
            for (int i = messagesArray.size() - 1; i >= 0; i--) {
                JsonObject tailMsg = messagesArray.get(i).getAsJsonObject();
                if ("user".equalsIgnoreCase(tailMsg.get("role").getAsString())) {
                    tailMsg.addProperty("content", tailMsg.get("content").getAsString() + pendingSkillContext);
                    break;
                }
            }
        }

        // 验证消息数组（显式检查字段存在性与非空，避免 getAsString() 对缺失字段抛 IllegalStateException）
        for (int i = 0; i < messagesArray.size(); i++) {
            JsonObject msg = messagesArray.get(i).getAsJsonObject();
            if (!msg.has("role") || msg.get("role").isJsonNull()
                    || !msg.has("content") || msg.get("content").isJsonNull()) {
                plugin.getLogger().severe("[AI 请求] 在消息数组索引 " + i + " 处检测到空值");
                throw new IllegalArgumentException("消息验证失败: 数组中存在空值");
            }
        }

        // 如果消息数量过少，添加备用用户消息
        if (messagesArray.size() <= 1) {
            JsonObject m = new JsonObject();
            m.addProperty("role", "user");
            m.addProperty("content", "hello");
            messagesArray.add(m);
            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[AI 请求] 已添加备用用户消息");
            }
        }

        return messagesArray;
    }

    /**
     * 原生函数调用门控：开关开启 && 模型支持 && 会话未降级时，把 tools 数组按对应协议格式挂到请求体。
     */
    private void attachNativeTools(JsonObject bodyJson, org.bukkit.entity.Player player,
                                   DialogueSession session, String model, org.YanPl.manager.ToolRegistry.ToolFormat format) {
        // chatSimple 等一次性调用无玩家，不挂 tools
        if (player == null) {
            return;
        }
        boolean nativeActive = plugin.getConfigManager().isNativeToolCallingEnabled()
                && session != null && !session.isNativeToolsDegraded()
                && org.YanPl.manager.ToolRegistry.isNativeActiveForModel(true, model);
        if (!nativeActive) {
            return;
        }
        bodyJson.add("tools", org.YanPl.manager.ToolRegistry.buildToolsArray(plugin, player, session, format));
        // OpenAI chat/completions 格式：显式声明并行调用与自动选择。
        // Cloudflare Workers AI（gemma 等）缺少 parallel_tool_calls 时会退化到单调用，
        // 导致"请同时给我苹果和木头"只返回一个工具调用。Responses/Anthropic 无此字段组合。
        if (format == org.YanPl.manager.ToolRegistry.ToolFormat.CHAT_COMPLETIONS) {
            bodyJson.addProperty("parallel_tool_calls", true);
            bodyJson.addProperty("tool_choice", "auto");
        }
    }

    /**
     * 附加主对话采样温度（fancy.temperature 配置）。
     * 配置为 null（未配置）时不发送字段，跟随模型默认；
     * 配置为 0 时发送 temperature=0（完全确定性输出）。
     */
    private void attachTemperature(JsonObject bodyJson) {
        Double temperature = plugin.getConfigManager().getFancyTemperature();
        if (temperature != null) {
            bodyJson.addProperty("temperature", temperature);
        }
    }

    /**
     * 附加"关闭思考"参数（仅降级重试时生效）。
     * gemma-4 等思考模型的 thinking 是能力来源（工具调用、复杂任务依赖它），
     * 正常请求必须保持开启；仅当流式检测到"思考循环"降级重试时，
     * 通过 Workers AI 官方支持的 chat_template_kwargs.enable_thinking=false
     * 让模型跳过内心戏直接回答（牺牲一点能力换可用性）。
     * FancyConsole 是 CF 思考模型路由（fancy.model 常为 default），始终附加；
     * CF 直连仅 gemma 系模型附加，避免影响 gpt-oss 等其他模型。
     */
    private void attachThinkingControl(JsonObject bodyJson, String model, boolean noThinking, boolean fancyConsole) {
        if (!noThinking) {
            return;
        }
        if (fancyConsole || (model != null && model.toLowerCase().contains("gemma"))) {
            JsonObject chatTemplateKwargs = new JsonObject();
            chatTemplateKwargs.addProperty("enable_thinking", false);
            bodyJson.add("chat_template_kwargs", chatTemplateKwargs);
        }
    }

    /**
     * 附加主对话采样温度（Anthropic 协议限定 0.0-1.0，超出范围会被上游 400，这里钳制）。
     * 配置为 null（未配置）时不发送字段，跟随模型默认。
     */
    private void attachTemperatureAnthropic(JsonObject bodyJson) {
        Double temperature = plugin.getConfigManager().getFancyTemperature();
        if (temperature != null) {
            bodyJson.addProperty("temperature", Math.max(0.0, Math.min(1.0, temperature)));
        }
    }

    /** Bearer 鉴权请求头（OpenAI 兼容 / Cloudflare 等通用）。 */
    private java.util.Map<String, String> bearerHeaders(String apiKey) {
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + apiKey);
        headers.put("Content-Type", "application/json; charset=utf-8");
        return headers;
    }

    /** Anthropic Messages 协议请求头：x-api-key 鉴权 + 固定版本号。 */
    private java.util.Map<String, String> anthropicHeaders(String apiKey) {
        java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
        headers.put("x-api-key", apiKey);
        headers.put("anthropic-version", "2023-06-01");
        headers.put("Content-Type", "application/json; charset=utf-8");
        return headers;
    }

    /** 统一构建 POST 请求：按序套用请求头并挂超时。 */
    private HttpRequest buildPostRequest(String url, java.util.Map<String, String> headers, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        for (java.util.Map.Entry<String, String> entry : headers.entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        return builder.build();
    }

    /** Anthropic 端点补全：官方/网关的裸域名、带 /v1、完整 /v1/messages 三种写法统一收敛到 /v1/messages。 */
    private String buildAnthropicApiUrl(String apiUrl) {
        if (apiUrl.contains("/v1/messages")) {
            return apiUrl;
        }
        String base = apiUrl;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith("/v1")) {
            return base + "/messages";
        }
        return base + "/v1/messages";
    }

    /** Responses 端点补全：裸域名/带 /v1/旧 chat-completions 写法统一收敛到 Responses 端点。 */
    private String buildResponsesApiUrl(String apiUrl) {
        if (apiUrl.contains("/responses")) {
            return apiUrl;
        }
        String base = apiUrl;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.contains("/chat/completions")) {
            // 用户沿用旧端点配置时自动切换到 responses
            return base.replace("/chat/completions", "/responses");
        }
        if (base.endsWith("/v1")) {
            return base + "/responses";
        }
        return base + "/v1/responses";
    }

    /**
     * 从 OpenAI 形态消息数组构建 Anthropic Messages 请求体：
     * system 消息摘出拼到顶层 system 字段，其余 user/assistant 纯文本消息直传；
     * max_tokens 为协议必填字段。
     */
    private JsonObject buildAnthropicBody(JsonArray messagesArray, String model, boolean stream) {
        return buildAnthropicBody(messagesArray, model, stream, false);
    }

    /**
     * 构建 Anthropic 请求体。
     * @param enableCaching true 时启用 Anthropic 显式 prompt caching：
     *                      system 块尾部 + 最后一条消息各打一个 cache_control 断点
     *                      （系统提示词与工具定义作为稳定前缀被缓存，末条断点随对话前移复用历史缓存）。
     *                      一次性调用（标题生成等）不要开启，避免只写不读的 1.25 倍写入成本。
     */
    private JsonObject buildAnthropicBody(JsonArray messagesArray, String model, boolean stream, boolean enableCaching) {
        JsonArray chatMessages = new JsonArray();
        StringBuilder systemBuffer = new StringBuilder();
        for (JsonElement element : messagesArray) {
            JsonObject m = element.getAsJsonObject();
            if ("system".equalsIgnoreCase(m.get("role").getAsString())) {
                if (systemBuffer.length() > 0) {
                    systemBuffer.append("\n\n");
                }
                systemBuffer.append(m.get("content").getAsString());
            } else {
                chatMessages.add(m);
            }
        }
        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.addProperty("max_tokens", plugin.getConfigManager().getAnthropicMaxTokens());
        if (systemBuffer.length() > 0) {
            if (enableCaching) {
                // cache_control 只能挂在 content 块上，system 需用块数组形态
                JsonObject block = new JsonObject();
                block.addProperty("type", "text");
                block.addProperty("text", systemBuffer.toString());
                block.add("cache_control", cacheControlEphemeral());
                JsonArray systemBlocks = new JsonArray();
                systemBlocks.add(block);
                bodyJson.add("system", systemBlocks);
            } else {
                bodyJson.addProperty("system", systemBuffer.toString());
            }
        }
        if (enableCaching && !chatMessages.isEmpty()) {
            markLastAnthropicMessageCacheBreakpoint(chatMessages);
        }
        bodyJson.add("messages", chatMessages);
        attachTemperatureAnthropic(bodyJson);
        if (stream) {
            bodyJson.addProperty("stream", true);
        }
        return bodyJson;
    }

    /** Anthropic ephemeral 缓存断点标记（默认 5 分钟 TTL，命中一次即续期）。 */
    private JsonObject cacheControlEphemeral() {
        JsonObject cacheControl = new JsonObject();
        cacheControl.addProperty("type", "ephemeral");
        return cacheControl;
    }

    /**
     * 把最后一条消息的文本内容改成「文本块 + cache_control」形态，
     * 使本轮之前的完整前缀（system/工具/历史）进入缓存，下一轮从该断点读取。
     */
    private void markLastAnthropicMessageCacheBreakpoint(JsonArray chatMessages) {
        JsonObject last = chatMessages.get(chatMessages.size() - 1).getAsJsonObject();
        if (!last.has("content")) {
            return;
        }
        JsonElement contentEl = last.get("content");
        if (contentEl == null || contentEl.isJsonNull()) {
            return;
        }
        if (contentEl.isJsonArray()) {
            // 已是块数组（当前流程不会出现）：给最后一个文本块挂断点即可
            JsonArray blocks = contentEl.getAsJsonArray();
            if (!blocks.isEmpty() && blocks.get(blocks.size() - 1).isJsonObject()) {
                JsonObject lastBlock = blocks.get(blocks.size() - 1).getAsJsonObject();
                if (!lastBlock.has("cache_control")) {
                    lastBlock.add("cache_control", cacheControlEphemeral());
                }
            }
            return;
        }
        if (!contentEl.isJsonPrimitive()) {
            return;
        }
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", contentEl.getAsString());
        block.add("cache_control", cacheControlEphemeral());
        JsonArray blocks = new JsonArray();
        blocks.add(block);
        last.add("content", blocks);
    }

    /**
     * 构建 OpenAI Responses 请求体：system 消息摘出拼到 instructions 字段，
     * 其余消息作为 input 数组直传（content 为字符串的简化形态，官方协议支持）。
     */
    private JsonObject buildResponsesBody(JsonArray messagesArray, String model, boolean stream) {
        return buildResponsesBody(messagesArray, model, stream, null);
    }

    /**
     * 构建 Responses 请求体。
     * @param promptCacheKey 非空时附加 prompt_cache_key：同一会话固定 key，
     *                       让上游把请求路由到相近节点，提高自动前缀缓存命中率；
     *                       一次性调用（标题生成等）传 null 不附加。
     */
    private JsonObject buildResponsesBody(JsonArray messagesArray, String model, boolean stream, String promptCacheKey) {
        JsonArray inputItems = new JsonArray();
        StringBuilder systemBuffer = new StringBuilder();
        for (JsonElement element : messagesArray) {
            JsonObject m = element.getAsJsonObject();
            if ("system".equalsIgnoreCase(m.get("role").getAsString())) {
                if (systemBuffer.length() > 0) {
                    systemBuffer.append("\n\n");
                }
                systemBuffer.append(m.get("content").getAsString());
            } else {
                inputItems.add(m);
            }
        }
        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        if (systemBuffer.length() > 0) {
            bodyJson.addProperty("instructions", systemBuffer.toString());
        }
        bodyJson.add("input", inputItems);
        // Responses API 的输出上限字段名与 chat/completions 不同
        bodyJson.addProperty("max_output_tokens", 10000);
        if (promptCacheKey != null && !promptCacheKey.isEmpty()) {
            bodyJson.addProperty("prompt_cache_key", promptCacheKey);
        }
        attachTemperature(bodyJson);
        if (stream) {
            bodyJson.addProperty("stream", true);
        }
        return bodyJson;
    }

    /** 会话级缓存路由键：同一会话的请求固定 key，缩短上游缓存路由距离。 */
    private String sessionPromptCacheKey(DialogueSession session) {
        if (session == null || session.getSessionUUID() == null || session.getSessionUUID().isEmpty()) {
            return null;
        }
        return "fh-" + session.getSessionUUID();
    }

    /**
     * 400/422 硬拒回退：克隆请求体并去掉 tools 字段，重试走文本协议。
     * tool_choice/parallel_tool_calls 与 tools 配对，一并移除，避免无 tools 时残留触发部分 provider 报错。
     */
    private JsonObject stripTools(JsonObject bodyJson) {
        JsonObject clone = new JsonObject();
        for (String key : bodyJson.keySet()) {
            if (!"tools".equals(key) && !"tool_choice".equals(key) && !"parallel_tool_calls".equals(key)) {
                clone.add(key, bodyJson.get(key));
            }
        }
        return clone;
    }

    /**
     * 原生函数调用被 provider 拒绝后的通用回退：去 tools 重试同一条请求。
     * 标记会话降级（后续不再发 tools），返回重试结果；重试仍失败则返回 null（由调用方按原错误处理）。
     * 请求头由调用方给定（Bearer / Anthropic x-api-key 两种鉴权形态都能复用）。
     */
    private AIResponse retryWithoutTools(String apiUrl, java.util.Map<String, String> headers, String requestBody, String failedBody,
                                         DialogueSession session) {
        try {
            // 先把上游的错误原文留下：400 不一定是"不支持工具"，也可能是 reasoning_content 缺失之类的
            // 请求格式问题。降级会把真实原因掩盖成一次静默的协议切换，不留原文事后无从排查。
            String upstream = failedBody == null ? "" : failedBody.trim();
            if (upstream.length() > 500) {
                upstream = upstream.substring(0, 500) + "...";
            }
            plugin.getLogger().warning("[AI] provider 拒绝原生函数调用（400/422），降级为文本协议重试。上游错误: " + upstream);
            JsonObject bodyJson = gson.fromJson(requestBody, JsonObject.class);
            JsonObject noTools = stripTools(bodyJson);
            session.setNativeToolsDegraded(true);
            String retryBody = gson.toJson(noTools);
            HttpRequest retry = buildPostRequest(apiUrl, headers, retryBody);
            HttpResponse<String> resp = sendWithRetry(retry);
            if (resp.statusCode() == 200) {
                logInteraction(session, retryBody, resp.body());
                JsonObject resultJson = gson.fromJson(resp.body(), JsonObject.class);
                return responseParser.parseResponse(resultJson);
            }
            plugin.getLogger().warning("[AI] 降级重试仍失败: " + resp.statusCode() + " " + resp.body());
        } catch (Exception e) {
            plugin.getLogger().warning("[AI] 降级重试异常: " + e.getMessage());
        }
        return null;
    }

    private String fetchAccountId() throws IOException {
        // 从 Cloudflare API 获取 Account ID 并缓存，依赖配置中的 cf_key
        if (cachedAccountId != null) return cachedAccountId;

        String cfKey = plugin.getConfigManager().getCloudflareCfKey();
        if (cfKey.isEmpty()) {
            plugin.getLogger().severe("[AI 错误] 未配置 Cloudflare API Key");
            throw new IOException("§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台");
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(ACCOUNTS_URL))
                    .header("Authorization", "Bearer " + cfKey)
                    .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                    .GET()
                    .build();

            HttpResponse<String> response = sendWithRetry(request);

            if (response.statusCode() != 200) {
                plugin.getLogger().warning("[AI 错误] 获取 Account ID 失败: " + response.statusCode());
                plugin.getLogger().warning("[AI 错误] 响应体: " + response.body());
                throw new IOException("§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台");
            }

            JsonObject resultJson = gson.fromJson(response.body(), JsonObject.class);

            if (resultJson.has("result") && resultJson.getAsJsonArray("result").size() > 0) {
                cachedAccountId = resultJson.getAsJsonArray("result").get(0).getAsJsonObject().get("id").getAsString();
                return cachedAccountId;
            } else {
                plugin.getLogger().warning("[AI 错误] 未找到关联的 CloudFlare 账户");
                throw new IOException("§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            plugin.getLogger().warning("[AI 错误] 获取 Account ID 被中断: " + e.getMessage());
            throw new IOException("获取 Account ID 被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 构建 Cloudflare API 请求 URL
     * 如果配置了 proxy_url，则直接使用代理地址，跳过 Account ID 解析
     * 否则使用标准 Cloudflare API 地址
     */
    private String buildCloudflareApiUrl(String endpoint) throws IOException {
        String proxyUrl = plugin.getConfigManager().getCloudflareProxyUrl();
        if (proxyUrl != null && !proxyUrl.isEmpty()) {
            return proxyUrl + "/v1/" + endpoint;
        }
        String accountId = fetchAccountId();
        return String.format("https://api.cloudflare.com/client/v4/accounts/%s/ai/v1/%s", accountId, endpoint);
    }

    public AIResponse chat(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts) throws IOException {
        checkConfigLoaded();

        // 检测是否启用 FancyConsole 模式
        if (plugin.getConfigManager().isFancyConsoleAi()) {
            return chatWithFancyConsole(player, session, systemPrompts);
        }
        // 检测是否启用 DeepSeek 官方 API
        if (plugin.getConfigManager().isDeepSeekAi()) {
            return chatWithDeepSeek(player, session, systemPrompts);
        }
        // 检测是否启用 Anthropic Messages 协议
        if (plugin.getConfigManager().isAnthropicAi()) {
            return chatWithAnthropic(player, session, systemPrompts);
        }
        // 检测是否启用 OpenAI 模式
        if ("openai".equalsIgnoreCase(plugin.getConfigManager().getProvider())) {
            return chatWithOpenAI(player, session, systemPrompts);
        }
        // 否则使用 CloudFlare Workers AI
        return chatWithCloudFlare(player, session, systemPrompts);
    }

    /**
     * 使用 FancyConsole 进行对话（OpenAI 兼容格式）
     */
    private AIResponse chatWithFancyConsole(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts) throws IOException {
        String apiUrl = plugin.getConfigManager().getFancyApiUrl();
        String apiKey = plugin.getFancyConsoleManager().getApiKey();
        String model = plugin.getConfigManager().getFancyModel();

        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("§zFancyHelper§b§r §7> §c未绑定 API Key。请先使用 §b/fancyhelper bind <API Key> §c绑定。");
        }

        if (!apiUrl.contains("/v1/chat/completions")) {
            if (apiUrl.endsWith("/")) {
                apiUrl += "v1/chat/completions";
            } else {
                apiUrl += "/v1/chat/completions";
            }
        }

        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, false);

        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.add("messages", messagesArray);
        bodyJson.addProperty("max_tokens", 10000);
        attachTemperature(bodyJson);
        attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.CHAT_COMPLETIONS);

        String requestBody = gson.toJson(bodyJson);

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[FancyConsole] 请求: " + apiUrl + " 模型: " + model);
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response;
        try {
            response = sendWithRetry(request);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new IOException("§zFancyHelper§b§r §7> §c请求超时，请稍后重试。", e);
        } catch (java.net.ConnectException e) {
            throw new IOException("§zFancyHelper§b§r §7> §c无法连接到 FancyConsole 服务器。", e);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IOException("§zFancyHelper§b§r §7> §c网络错误: " + e.getMessage(), e);
        }

        String responseBody = response.body();
        if (response.statusCode() != 200) {
            plugin.getLogger().warning("[FancyConsole] API 错误: " + response.statusCode() + " " + responseBody);
            // 原生函数调用被 provider 拒绝（400/422）：去掉 tools 重试，走文本协议
            if (requestBody.contains("\"tools\"") && (response.statusCode() == 400 || response.statusCode() == 422)) {
                AIResponse degraded = retryWithoutTools(apiUrl, bearerHeaders(apiKey), requestBody, responseBody, session);
                if (degraded != null) {
                    return degraded;
                }
            }
            logInteraction(session, requestBody, responseBody);
            throw new IOException("§zFancyHelper§b§r §7> §cAPI 请求失败 (" + response.statusCode() + ")");
        }

        logInteraction(session, requestBody, responseBody);

        JsonObject resultJson = gson.fromJson(responseBody, JsonObject.class);
        return responseParser.parseResponse(resultJson);
    }

    /**
     * 使用 OpenAI 兼容 API 进行对话
     */
    private AIResponse chatWithOpenAI(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts) throws IOException {
        String apiUrl = plugin.getConfigManager().getOpenAiApiUrl();
        String apiKey = plugin.getConfigManager().getOpenAiApiKey();
        String model = plugin.getConfigManager().getOpenAiModel();

        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("§zFancyHelper§b§r §7> §f请先在配置文件中设置 openai.api_key。");
        }

        if (model == null || model.isEmpty()) {
            model = "gpt-4o";
            plugin.getLogger().warning("[AI] OpenAI 模型名称为空，已回退到默认值: " + model);
        }

        // openai.protocol: responses 时走 Responses API 构建（chat-completions 为默认，行为与旧版一致）
        if (plugin.getConfigManager().isOpenAiResponsesProtocol()) {
            return chatWithResponsesCompat(player, session, systemPrompts, apiUrl, apiKey, model);
        }
        return chatWithOpenAICompat(player, session, systemPrompts, apiUrl, apiKey, model);
    }

    /**
     * OpenAI Responses API 对话核心流程（openai.provider 且 protocol=responses 时使用）
     */
    private AIResponse chatWithResponsesCompat(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts,
                                               String apiUrl, String apiKey, String model) throws IOException {
        apiUrl = buildResponsesApiUrl(apiUrl);
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 使用 OpenAI Responses API: " + apiUrl);
            plugin.getLogger().info("[AI 请求] 模型: " + model);
        }

        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, false);
        JsonObject bodyJson = buildResponsesBody(messagesArray, model, false, sessionPromptCacheKey(session));
        attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.RESPONSES);

        String bodyString = gson.toJson(bodyJson);

        try {
            HttpResponse<String> response = sendWithRetryable(apiUrl, bearerHeaders(apiKey), bodyString);
            String responseBody = response.body();
            int statusCode = response.statusCode();

            // 记录原始输入和输出到调试日志文件
            logInteraction(session, bodyString, responseBody);

            // 部分 Responses 兼容网关不认 prompt_cache_key：去掉后重试一次
            if ((statusCode == 400 || statusCode == 422) && bodyJson.has("prompt_cache_key")) {
                plugin.getLogger().warning("[AI] 上游拒绝 prompt_cache_key (" + statusCode + ")，去掉后重试...");
                bodyJson.remove("prompt_cache_key");
                bodyString = gson.toJson(bodyJson);
                response = sendWithRetryable(apiUrl, bearerHeaders(apiKey), bodyString);
                responseBody = response.body();
                statusCode = response.statusCode();
                logInteraction(session, bodyString, responseBody);
            }

            if (statusCode != 200) {
                // 特殊处理 Content Exists Risk（内容风控）
                if (statusCode == 400 && responseBody != null && responseBody.contains("Content Exists Risk")) {
                    plugin.getLogger().warning("[AI 错误] 对话内容触发了内容风控 (Content Exists Risk)");
                    throw new IOException("§zFancyHelper§b§r §7> §f对话内容触发了风控，请新建对话后重试");
                }

                // 原生函数调用被 provider 拒绝（400/422）：去掉 tools 重试，走文本协议
                if ((statusCode == 400 || statusCode == 422) && bodyString.contains("\"tools\"")) {
                    AIResponse degraded = retryWithoutTools(apiUrl, bearerHeaders(apiKey), bodyString, responseBody, session);
                    if (degraded != null) {
                        return degraded;
                    }
                }

                throw new IOException("§zFancyHelper§b§r §7> §fAPI 请求失败 (" + statusCode + ")");
            }

            JsonObject resultJson = gson.fromJson(responseBody, JsonObject.class);
            return responseParser.parseResponse(resultJson);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Responses API 调用被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 使用 Anthropic Messages 协议进行对话（官方 Claude API 或任意兼容网关）
     */
    private AIResponse chatWithAnthropic(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts) throws IOException {
        String apiUrl = buildAnthropicApiUrl(plugin.getConfigManager().getAnthropicApiUrl());
        String apiKey = plugin.getConfigManager().getAnthropicApiKey();
        String model = plugin.getConfigManager().getAnthropicModel();

        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("§zFancyHelper§b§r §7> §f请先在配置文件中设置 anthropic.api_key。");
        }
        if (model == null || model.isEmpty()) {
            model = "claude-sonnet-4-5";
            plugin.getLogger().warning("[AI] Anthropic 模型名称为空，已回退到默认值: " + model);
        }

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 使用 Anthropic Messages API: " + apiUrl);
            plugin.getLogger().info("[AI 请求] 模型: " + model);
        }

        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, false);
        JsonObject bodyJson = buildAnthropicBody(messagesArray, model, false, true);
        attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.ANTHROPIC);

        String bodyString = gson.toJson(bodyJson);

        try {
            HttpResponse<String> response = sendWithRetryable(apiUrl, anthropicHeaders(apiKey), bodyString);
            String responseBody = response.body();
            int statusCode = response.statusCode();

            // 记录原始输入和输出到调试日志文件
            logInteraction(session, bodyString, responseBody);

            // 第三方 Anthropic 协议实现可能不认 cache_control（返回 400/422）：
            // 去掉缓存断点重试一次，保证缓存优化不会拖垮基本可用性
            if ((statusCode == 400 || statusCode == 422) && bodyString.contains("cache_control")) {
                plugin.getLogger().warning("[AI] 上游拒绝 cache_control (" + statusCode + ")，去掉缓存断点重试...");
                bodyJson = buildAnthropicBody(messagesArray, model, false, false);
                attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.ANTHROPIC);
                bodyString = gson.toJson(bodyJson);
                response = sendWithRetryable(apiUrl, anthropicHeaders(apiKey), bodyString);
                responseBody = response.body();
                statusCode = response.statusCode();
                logInteraction(session, bodyString, responseBody);
            }

            if (statusCode != 200) {
                // 原生函数调用被 provider 拒绝（400/422）：去掉 tools 重试，走文本协议
                if ((statusCode == 400 || statusCode == 422) && bodyString.contains("\"tools\"")) {
                    AIResponse degraded = retryWithoutTools(apiUrl, anthropicHeaders(apiKey), bodyString, responseBody, session);
                    if (degraded != null) {
                        return degraded;
                    }
                }

                throw new IOException("§zFancyHelper§b§r §7> §fAPI 请求失败 (" + statusCode + ")");
            }

            JsonObject resultJson = gson.fromJson(responseBody, JsonObject.class);
            return responseParser.parseResponse(resultJson);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Anthropic API 调用被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 使用 DeepSeek 官方 API 进行对话（OpenAI 兼容格式）
     * 项目针对 DeepSeek 的优化（原生工具严格 schema、V4 思考模式 reasoning_content 回传、
     * 上下文缓存统计等）均按模型名生效，走此分支自动继承
     */
    private AIResponse chatWithDeepSeek(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts) throws IOException {
        String apiKey = plugin.getConfigManager().getDeepSeekApiKey();
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("§zFancyHelper§b§r §7> §f请先设置 DeepSeek API Key（游戏内执行 /fancy init，或在 config.yml 填写 deepseek.api_key）。");
        }
        String model = plugin.getConfigManager().getDeepSeekModel();
        return chatWithOpenAICompat(player, session, systemPrompts,
                "https://api.deepseek.com/chat/completions", apiKey, model);
    }

    /**
     * 发送 POST 并对临时性错误（429/5xx）做指数退避重试（最多 3 次，带玩家回调）。
     * 各协议（chat-completions / Responses / Anthropic）共用的发送层；
     * 返回最终响应（可能仍是非 200，由调用方按各自协议处理错误）。
     */
    private HttpResponse<String> sendWithRetryable(String apiUrl, java.util.Map<String, String> headers,
                                                   String bodyString) throws IOException, InterruptedException {
        HttpRequest request = buildPostRequest(apiUrl, headers, bodyString);
        HttpResponse<String> response = sendWithRetry(request);
        String responseBody = response.body();
        int statusCode = response.statusCode();
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 响应] 状态码: " + statusCode);
        }

        // 处理临时性错误（可重试），包括：429、500、502、503、504
        int maxRetries = 3;
        int retryCount = 0;
        while (isRetryableError(statusCode) && retryCount < maxRetries) {
            retryCount++;

            String errorType = getErrorTypeDescription(statusCode);
            long waitSeconds = extractRetryAfter(response);

            if (waitSeconds <= 0) {
                // 使用指数退避策略：2秒、4秒、8秒
                waitSeconds = (long) Math.pow(2, retryCount);
            }

            plugin.getLogger().warning("[AI 重试] 收到 " + statusCode + " " + errorType + "，等待 " + waitSeconds + " 秒后重试 (" + retryCount + "/" + maxRetries + ")...");

            // 触发重试回调，通知玩家正在重试
            if (retryCallback != null) {
                if (statusCode == 429) {
                    // 429 错误使用特殊配色：黄色⁕ 白色
                    retryCallback.accept(statusCode, "请求速率达到上限，正在重试...");
                } else {
                    // 其他错误使用普通配色
                    retryCallback.accept(statusCode, "服务器繁忙，正在重试...");
                }
            }

            try {
                Thread.sleep(waitSeconds * 1000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                plugin.getLogger().warning("[AI 错误] OpenAI API 调用被中断: " + ie.getMessage());
                throw new IOException("OpenAI API 调用被中断: " + ie.getMessage(), ie);
            }

            // 重新发送请求
            response = sendWithRetry(request);
            responseBody = response.body();
            statusCode = response.statusCode();

            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[AI 响应] 重试后状态码: " + statusCode);
            }
        }
        return response;
    }

    /**
     * OpenAI 兼容对话核心流程（openai / deepseek 分支共用）
     */
    private AIResponse chatWithOpenAICompat(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts,
                                            String apiUrl, String apiKey, String model) throws IOException {
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 使用 OpenAI 兼容 API: " + apiUrl);
            plugin.getLogger().info("[AI 请求] 模型: " + model);
        }

        // 如果 API 地址不包含 /chat/completions，尝试自动补全（针对 OpenAI 兼容 API）
        if (!apiUrl.contains("/chat/completions")) {
            // 针对阿里云通义千问的特殊处理
            if (apiUrl.contains("aliyuncs.com")) {
                if (apiUrl.endsWith("/")) {
                    apiUrl += "compatible-mode/v1/chat/completions";
                } else {
                    apiUrl += "/compatible-mode/v1/chat/completions";
                }
            } else {
                // 通用处理：在 URL 末尾添加 /chat/completions
                if (apiUrl.endsWith("/")) {
                    apiUrl += "chat/completions";
                } else {
                    apiUrl += "/chat/completions";
                }
            }
            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[AI 请求] 检测到 OpenAI 兼容 API，已自动补全路径：" + apiUrl);
            }
        }

        // 构建消息数组
        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, true);

        // 构建请求体
        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.add("messages", messagesArray);
        bodyJson.addProperty("max_tokens", 10000);
        attachTemperature(bodyJson);
        attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.CHAT_COMPLETIONS);

        // 对于支持推理参数的模型（如 deepseek-reasoner、o1、qwen-max 等），添加推理参数
        if (model.contains("reasoner") || model.contains("o1") || model.contains("deepseek") || model.contains("qwen")) {
        }

        String bodyString = gson.toJson(bodyJson);
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 消息数: " + messagesArray.size());
        }

        try {
            HttpResponse<String> response = sendWithRetryable(apiUrl, bearerHeaders(apiKey), bodyString);
            String responseBody = response.body();
            int statusCode = response.statusCode();

            // 调试日志：输出响应体前 500 个字符
            if (responseBody != null && plugin.getConfigManager().isDebug()) {
                String debugBody = responseBody.length() > 500 ? responseBody.substring(0, 500) + "..." : responseBody;
                plugin.getLogger().info("[AI 调试] 响应体内容: " + debugBody);
            }

            // 记录原始输入和输出到调试日志文件
            logInteraction(session, bodyString, responseBody);

            if (statusCode != 200) {
                // 特殊处理 Content Exists Risk（内容风控）
                if (statusCode == 400 && responseBody != null && responseBody.contains("Content Exists Risk")) {
                    plugin.getLogger().warning("[AI 错误] 对话内容触发了内容风控 (Content Exists Risk)");
                    throw new IOException("§zFancyHelper§b§r §7> §f对话内容触发了风控，请新建对话后重试");
                }

                // 原生函数调用被 provider 拒绝（400/422）：去掉 tools 重试，走文本协议
                if ((statusCode == 400 || statusCode == 422) && bodyString.contains("\"tools\"")) {
                    AIResponse degraded = retryWithoutTools(apiUrl, bearerHeaders(apiKey), bodyString, responseBody, session);
                    if (degraded != null) {
                        return degraded;
                    }
                }

                // Cloudflare 429 Neurons 耗尽
                if (statusCode == 429 && "cloudflare".equalsIgnoreCase(plugin.getConfigManager().getProvider())) {
                    String errorMsg = getCloudflare429Message();
                    plugin.getLogger().warning("[AI] CF 429: Neurons 分配已耗尽");
                    throw new IOException(errorMsg);
                }

                String errorPrompt = getErrorPrompt(statusCode);
                String errorLogMsg = getErrorLogMessage(statusCode);
                String errorMsg;
                if (errorPrompt != null) {
                    errorMsg = errorPrompt;
                    plugin.getLogger().warning(errorLogMsg);
                } else {
                    errorMsg = "§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台";
                    plugin.getLogger().warning("状态码: " + statusCode);
                    plugin.getLogger().warning("响应体: " + responseBody);
                }
                throw new IOException(errorMsg);
            }

            JsonObject responseJson = gson.fromJson(responseBody, JsonObject.class);
            AIResponse aiResponse = responseParser.parseResponse(responseJson);

            if (aiResponse != null && aiResponse.getContent() != null) {
                String thoughtContent = aiResponse.getThought();
                if (thoughtContent != null && !thoughtContent.isEmpty()) {
                    if (plugin.getConfigManager().isDebug()) {
                        plugin.getLogger().info("[AI] 检测到思考内容 (长度: " + thoughtContent.length() + ")");
                    }
                }
                return aiResponse;
            }

            plugin.getLogger().warning("[AI 错误] 无法解析 OpenAI API 响应: " + responseBody);
            throw new IOException("§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            plugin.getLogger().warning("[AI 错误] OpenAI API 调用被中断: " + e.getMessage());
            throw new IOException("OpenAI API 调用被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 从 HTTP 响应头中提取 Retry-After 值
     * @param response HTTP 响应
     * @return 等待秒数，如果未找到则返回 0
     */
    private long extractRetryAfter(HttpResponse<String> response) {
        // 尝试获取 Retry-After 头
        String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
        if (retryAfter != null && !retryAfter.isEmpty()) {
            try {
                // Retry-After 可以是秒数或 HTTP 日期
                return Long.parseLong(retryAfter);
            } catch (NumberFormatException e) {
                // 如果不是数字，可能是 HTTP 日期格式，这里简化处理
                plugin.getLogger().warning("[AI 速率限制] 无法解析 Retry-After 头: " + retryAfter);
            }
        }
        return 0;
    }

    /**
     * 判断 HTTP 状态码是否为可重试的临时性错误
     * @param statusCode HTTP 状态码
     * @return 是否可重试
     */
    private boolean isRetryableError(int statusCode) {
        // 429: 速率限制
        // 500: 服务器内部错误
        // 502: 网关错误
        // 503: 服务不可用
        // 504: 网关超时
        return statusCode == 429 || statusCode == 500 || statusCode == 502 || statusCode == 503 || statusCode == 504;
    }

    /**
     * 获取错误类型的描述
     * @param statusCode HTTP 状态码
     * @return 错误类型描述
     */
    private String getErrorTypeDescription(int statusCode) {
        switch (statusCode) {
            case 400:
                return "请求体有问题";
            case 401:
                return "API-key 不正确";
            case 402:
                return "余额不足";
            case 422:
                return "请求体有问题";
            case 429:
                return "速率限制";
            case 500:
                return "服务器内部错误";
            case 502:
                return "网关错误";
            case 503:
                return "服务不可用";
            case 504:
                return "网关超时";
            default:
                return "错误";
        }
    }

    /**
     * 获取错误的详细提示消息（带颜色，用于玩家显示）
     * @param statusCode HTTP 状态码
     * @return 错误提示消息
     */
    private String getErrorPrompt(int statusCode) {
        switch (statusCode) {
            case 400:
                return "§zFancyHelper§b§r §7> §f构造的请求体有问题，请向开发者报告此错误";
            case 401:
                return "§zFancyHelper§b§r §7> §fAPI-key填写不正确，请检查config.yml [https://blog.baicaizhale.top/post/whyusee2]";
            case 402:
                return "§zFancyHelper§b§r §7> §f开放平台显示您的余额不足，请检查您的开放平台余额";
            case 422:
                return "§zFancyHelper§b§r §7> §f构造的请求体有问题，请向开发者报告此错误";
            case 429:
                return null; // 429 错误会自动重试，不需要提示
            case 500:
                return "§zFancyHelper§b§r §7> §f开放平台出现问题，请等待恢复";
            case 503:
                return "§zFancyHelper§b§r §7> §f开放平台出现问题，请等待恢复";
            default:
                return null;
        }
    }

    /**
     * 获取 Cloudflare 429 错误的提示消息
     * 根据是否使用默认 key 返回不同提示
     */
    private String getCloudflare429Message() {
        String defaultKey = "maF_cBg4UXnWgTaE8t8tdAq-iGZ5osv6CHxm2nH0";
        String cfKey = plugin.getConfigManager().getCloudflareCfKey();
        if (defaultKey.equals(cfKey)) {
            return "§zFancyHelper§b§r §7> §f默认配置的Neurons分配已耗尽，请换用您自己的key继续使用。参见https://blog.baicaizhale.top/post/create-cf-key-for-fhai";
        }
        return "§zFancyHelper§b§r §7> §f今天的Neurons配额已耗尽，明天再来？";
    }

    /**
     * 获取错误的控制台日志消息（纯文本，无颜色）
     * @param statusCode HTTP 状态码
     * @return 错误日志消息
     */
    private String getErrorLogMessage(int statusCode) {
        switch (statusCode) {
            case 400:
                return "构造的请求体有问题，请向开发者报告此错误";
            case 401:
                return "API-key填写不正确，请检查config.yml [了解更多: https://blog.baicaizhale.top/post/whyusee2]";
            case 402:
                return "开放平台显示您的余额不足，请检查您的开放平台余额";
            case 422:
                return "构造的请求体有问题，请向开发者报告此错误";
            case 429:
                return "请求速率达到上限";
            case 500:
                return "开放平台出现问题，请等待恢复";
            case 503:
                return "开放平台出现问题，请等待恢复";
            default:
                return "API调用发生未知错误";
        }
    }

    /**
     * 使用 CloudFlare Workers AI 进行对话
     */
    private AIResponse chatWithCloudFlare(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts) throws IOException {
        // 将会话历史与 systemPrompt 打包为 CloudFlare Responses API 所需的 JSON，发起 HTTP 请求并解析返回
        String cfKey = plugin.getConfigManager().getCloudflareCfKey();
        String model = plugin.getConfigManager().getCloudflareModel();

        if (cfKey == null || cfKey.isEmpty()) {
            throw new IOException("§zFancyHelper§b§r §7> §f配置文件存在问题（未配置 Cloudflare cf_key）。");
        }

        if (model == null || model.isEmpty()) {
            model = "@cf/openai/gpt-oss-120b";
            plugin.getLogger().warning("[AI] 模型名称为空，已回退到默认值: " + model);
        }

        String endpoint = model.contains("gpt-oss") ? "responses" : "chat/completions";
        String url;
        try {
            url = buildCloudflareApiUrl(endpoint);
        } catch (IOException e) {
            plugin.getLogger().severe("[AI 错误] 获取 Account ID 失败: " + e.getMessage());
            plugin.getCloudErrorReport().report(e);
            throw e;
        }
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] URL: " + url);
        }

        boolean useResponsesApi = model.contains("gpt-oss");
        // 使用公共方法构建消息数组
        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, false);

        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.addProperty("max_tokens", 10000);
        attachTemperature(bodyJson);

        if (useResponsesApi) {
            bodyJson.add("input", messagesArray);
            JsonObject reasoning = new JsonObject();
            reasoning.addProperty("effort", "medium");
            reasoning.addProperty("summary", "detailed");
            bodyJson.add("reasoning", reasoning);
            // Responses API 格式的 tools（gpt-oss 原生支持函数调用）
            attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.RESPONSES);
        } else {
            bodyJson.add("messages", messagesArray);
            attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.CHAT_COMPLETIONS);
            if (model.contains("gpt") || model.contains("o1") || model.contains("deepseek-reasoner")) {
            }
        }

        String bodyString = gson.toJson(bodyJson);

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 模型: " + model);
            plugin.getLogger().info("[AI 请求] 数组中的总消息数: " + messagesArray.size());
        }

        if (bodyString.contains("\"content\":null") || bodyString.contains("\"role\":null")) {
            plugin.getLogger().severe("[AI 错误] 严重：载荷中包含空的 content 或 role！");
            plugin.getLogger().severe("[AI 错误] 完整载荷: " + bodyString);
            throw new IOException("§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台");
        }

        if (bodyString.matches(".*\"content\":\\s*\"\"\\s*[,}].*")) {
            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().warning("[AI 请求] 警告：检测到空的内容字符串");
            }
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + cfKey)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                    .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = sendWithRetry(request);
            String responseBody = response.body();
            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[AI 响应] 状态码: " + response.statusCode());
            }

            // 记录原始输入和输出到调试日志文件
            logInteraction(session, bodyString, responseBody);

            if (response.statusCode() != 200) {
                plugin.getLogger().warning("[AI 错误] 响应体: " + responseBody);

                // 特殊处理 Content Exists Risk（内容风控），不进行重试
                if (response.statusCode() == 400 && responseBody != null && responseBody.contains("Content Exists Risk")) {
                    plugin.getLogger().warning("[AI 错误] 对话内容触发了内容风控 (Content Exists Risk)");
                    throw new IOException("§zFancyHelper§b§r §7> §f对话内容触发了风控，请新建对话后重试");
                }

                // 如果是 400 (常见于 payload 错误) 或 500 (常见于推理模型参数不兼容)，保留完整上下文重试
                if ((response.statusCode() == 400 || response.statusCode() == 500) && responseBody != null) {
                    plugin.getLogger().warning("[AI] 检测到 CF API 错误 " + response.statusCode() + "，正在尝试使用完整上下文重试...");
                    // 400 且带 tools 时标记会话降级，后续轮次不再发 tools
                    if (response.statusCode() == 400 && bodyString.contains("\"tools\"")) {
                        session.setNativeToolsDegraded(true);
                    }
                    return retryWithSimplifiedPayload(player, session, model, useResponsesApi, url, cfKey, systemPrompts);
                }

                throw new IOException("AI 调用失败: " + response.statusCode() + " - " + responseBody);
            }

            JsonObject responseJson = gson.fromJson(responseBody, JsonObject.class);
            AIResponse aiResponse = responseParser.parseResponse(responseJson);
            
            if (aiResponse != null && aiResponse.getContent() != null) {
                String thoughtContent = aiResponse.getThought();
                if (thoughtContent != null) {
                    if (plugin.getConfigManager().isDebug()) {
                        plugin.getLogger().info("[AI] Detected thought content in API field (length: " + thoughtContent.length() + ")");
                    }
                } else if (aiResponse.getContent().contains("<thought>")) {
                    if (plugin.getConfigManager().isDebug()) {
                        plugin.getLogger().info("[AI] Detected thought tags inside text content");
                    }
                }
                return aiResponse;
            }

            plugin.getLogger().warning("[AI 错误] 无法解析响应: " + responseBody);
            throw new IOException("§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            plugin.getLogger().warning("[AI 错误] 调用被中断: " + e.getMessage());
            throw new IOException("AI 调用被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 使用完整上下文重试 API 请求
     * 当 API 返回 400 或 500 错误时，保留完整会话上下文（system 提示 + 全部历史消息）重试，
     * 仅去掉可能触发错误的 tools/reasoning 参数，避免压缩成单条消息导致 AI 丢失上下文答非所问。
     */
    private AIResponse retryWithSimplifiedPayload(org.bukkit.entity.Player player, DialogueSession session, String model, boolean useResponsesApi, 
                                                    String url, String cfKey, List<String> systemPrompts) throws IOException, InterruptedException {
        // 保留完整上下文重建消息数组（与原始请求一致，但不含 tools）
        JsonArray fullMessages = buildMessagesArray(player, session, systemPrompts, false);

        // 构建请求体（不附加 tools / tool_choice / parallel_tool_calls / reasoning）
        JsonObject simpleBody = new JsonObject();
        simpleBody.addProperty("model", model);
        simpleBody.addProperty("max_tokens", 10000);

        if (useResponsesApi) {
            simpleBody.add("input", fullMessages);
        } else {
            simpleBody.add("messages", fullMessages);
        }

        String simpleBodyString = gson.toJson(simpleBody);
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI Request] Retrying with full context payload: " + simpleBodyString);
        }

        HttpRequest simpleRequest = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Authorization", "Bearer " + cfKey)
                .header("Content-Type", "application/json; charset=utf-8")
                .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                .POST(HttpRequest.BodyPublishers.ofString(simpleBodyString, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> simpleResp = sendWithRetry(simpleRequest);
        String simpleRespBody = simpleResp.body();
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI Response - Retry] Code: " + simpleResp.statusCode());
        }

        // 记录重试的原始输入和输出到调试日志文件
        session.appendLog("SYSTEM", "Retrying with simplified payload...");
        logInteraction(session, simpleBodyString, simpleRespBody);

        if (simpleResp.statusCode() != 200) {
            plugin.getLogger().warning("[AI Error - Retry] 状态码: " + simpleResp.statusCode());
            plugin.getLogger().warning("[AI Error - Retry] 响应体: " + simpleRespBody);
            throw new IOException("§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台");
        }

        JsonObject responseJson = gson.fromJson(simpleRespBody, JsonObject.class);
        AIResponse retryResponse = responseParser.parseResponse(responseJson);
        if (retryResponse != null && retryResponse.getContent() != null) {
            return retryResponse;
        }
        plugin.getLogger().warning("[AI 错误] 无法解析重试响应: " + simpleRespBody);
        throw new IOException("§zFancyHelper§b§r §7> §fAPI调用发生未知错误，请查看控制台");
    }

    /**
     * 简单的单轮对话方法，不使用会话历史
     * @param prompt 用户提示
     * @return AI响应
     */
    public AIResponse chatSimple(String prompt) throws IOException {
        checkConfigLoaded();

        DialogueSession tempSession = new DialogueSession();
        tempSession.addMessage("user", prompt);
        // chatSimple 用于风险评估等一次性调用：不带玩家（无工具门控），直接走当前 provider
        List<String> defaultPrompts = java.util.Collections.singletonList("你是一个得力的助手。");
        if (plugin.getConfigManager().isFancyConsoleAi()) {
            return chatWithFancyConsole(null, tempSession, defaultPrompts);
        }
        if (plugin.getConfigManager().isDeepSeekAi()) {
            return chatWithDeepSeek(null, tempSession, defaultPrompts);
        }
        if (plugin.getConfigManager().isAnthropicAi()) {
            return chatWithAnthropic(null, tempSession, defaultPrompts);
        }
        if ("openai".equalsIgnoreCase(plugin.getConfigManager().getProvider())) {
            return chatWithOpenAI(null, tempSession, defaultPrompts);
        }
        return chatWithCloudFlare(null, tempSession, defaultPrompts);
    }

    /**
     * 简单的单轮对话方法（带系统提示），不使用会话历史、不挂工具、不带玩家上下文。
     * 上下文压缩、风险评估等一次性轻量任务复用主模型。
     * @param systemPrompt 系统提示
     * @param userPrompt 用户提示
     * @return AI响应
     */
    public AIResponse chatSimple(String systemPrompt, String userPrompt) throws IOException {
        checkConfigLoaded();

        DialogueSession tempSession = new DialogueSession();
        tempSession.addMessage("user", userPrompt);
        List<String> prompts = (systemPrompt == null || systemPrompt.isEmpty())
                ? java.util.Collections.singletonList("你是一个得力的助手。")
                : java.util.Collections.singletonList(systemPrompt);
        if (plugin.getConfigManager().isFancyConsoleAi()) {
            return chatWithFancyConsole(null, tempSession, prompts);
        }
        if (plugin.getConfigManager().isDeepSeekAi()) {
            return chatWithDeepSeek(null, tempSession, prompts);
        }
        if (plugin.getConfigManager().isAnthropicAi()) {
            return chatWithAnthropic(null, tempSession, prompts);
        }
        if ("openai".equalsIgnoreCase(plugin.getConfigManager().getProvider())) {
            return chatWithOpenAI(null, tempSession, prompts);
        }
        return chatWithCloudFlare(null, tempSession, prompts);
    }

    /**
     * 使用主模型生成对话标题（不用压缩模型）
     * @param firstMessage 第一条用户消息
     * @return 生成的标题（不超过15字）
     */
    public String generateTitle(String firstMessage) throws IOException {
        checkConfigLoaded();

        String provider = plugin.getConfigManager().getProvider();

        if (plugin.getConfigManager().isFancyConsoleAi()) {
            return generateTitleWithFancyConsole(firstMessage);
        }
        if (plugin.getConfigManager().isDeepSeekAi()) {
            return generateTitleWithDeepSeek(firstMessage);
        }
        if (plugin.getConfigManager().isAnthropicAi()) {
            return generateTitleWithAnthropic(firstMessage);
        }
        if ("openai".equalsIgnoreCase(provider)) {
            if (plugin.getConfigManager().isOpenAiResponsesProtocol()) {
                return generateTitleWithResponses(firstMessage);
            }
            return generateTitleWithOpenAI(firstMessage);
        } else {
            return generateTitleWithCloudFlare(firstMessage);
        }
    }

    /**
     * 使用 FancyConsole 生成标题
     */
    private String generateTitleWithFancyConsole(String firstMessage) throws IOException {
        return generateTitleWithRetryFancyConsole(firstMessage);
    }

    /**
     * 使用 FancyConsole 生成标题（带重试）
     */
    private String generateTitleWithRetryFancyConsole(String firstMessage) throws IOException {
        int maxRetries = 4;
        boolean reachedApi = false;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                String title = generateTitleFromFancyConsole(firstMessage);
                if (title != null) return title;
                reachedApi = true;
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试 JSON 解析失败");
            } catch (Exception e) {
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试失败: " + e.getMessage());
            }
        }

        if (reachedApi) return "";
        return null;
    }

    /**
     * 使用 FancyConsole 生成标题（单次尝试）
     */
    private String generateTitleFromFancyConsole(String firstMessage) throws IOException {
        String apiKey = plugin.getFancyConsoleManager().getApiKey();
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("未绑定 API Key");
        }

        String fancyUrl = plugin.getConfigManager().getFancyApiUrl();
        String model = plugin.getConfigManager().getFancyModel();

        // Auto-append path
        String url = fancyUrl;
        if (!url.contains("/chat/completions")) {
            url = url.replaceAll("/+$", "") + "/v1/chat/completions";
        }

        // Log the real URL we're calling
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[标题生成] 请求 URL: " + url);
        }

        JsonArray messagesArray = new JsonArray();
        JsonObject systemMsg = new JsonObject();
        systemMsg.addProperty("role", "system");
        systemMsg.addProperty("content", "Title labeling task. Output ONLY: {\"title\": \"topic summary\"}. Describe the TOPIC of the message, do NOT repeat it. Same language.");
        messagesArray.add(systemMsg);

        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", "Label this: " + firstMessage);
        messagesArray.add(userMsg);

        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.add("messages", messagesArray);
        bodyJson.addProperty("temperature", 0.3);

        String bodyString = gson.toJson(bodyJson);

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[标题生成] 请求体: " + bodyString);
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = sendWithRetry(request);
            String responseBody = response.body();

            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[标题生成] 响应 (" + response.statusCode() + "): " + responseBody);
            }

            if (response.statusCode() != 200) {
                plugin.getLogger().warning("[标题生成] FancyConsole API 错误: " + response.statusCode());
                throw new IOException("标题生成失败: " + response.statusCode());
            }

            return parseTitleFromResponse(responseBody);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("标题生成被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 使用 CloudFlare 生成标题（带重试）
     */
    private String generateTitleWithCloudFlare(String firstMessage) throws IOException {
        return generateTitleWithRetry(firstMessage, true);
    }

    /**
     * 使用 OpenAI 兼容 API 生成标题（带重试）
     */
    private String generateTitleWithOpenAI(String firstMessage) throws IOException {
        return generateTitleWithRetry(firstMessage, false);
    }

    /**
     * 生成标题的通用逻辑（带重试）
     * @param firstMessage 第一条用户消息
     * @param useCloudFlare 是否使用 CloudFlare
     * @return 标题，如果失败返回 null
     */
    private String generateTitleWithRetry(String firstMessage, boolean useCloudFlare) throws IOException {
        int maxRetries = 4;
        boolean reachedApi = false; // 是否有至少一次成功请求到 API

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                String title = useCloudFlare ?
                    generateTitleFromCloudFlare(firstMessage) :
                    generateTitleFromOpenAI(firstMessage);

                if (title != null) {
                    return title;
                }

                // title 为 null 表示 JSON 解析失败，但 API 请求成功
                reachedApi = true;
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试 JSON 解析失败");
            } catch (Exception e) {
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试失败: " + e.getMessage());
            }
        }

        if (reachedApi) {
            // API 请求成功过，但模型始终没有按要求输出 JSON
            return "";
        }
        // 全是网络/配置异常
        return null;
    }

    /**
     * 使用 CloudFlare 生成标题（单次尝试，使用主模型）
     */
    private String generateTitleFromCloudFlare(String firstMessage) throws IOException {
        String cfKey = plugin.getConfigManager().getCloudflareCfKey();
        String model = plugin.getConfigManager().getCloudflareModel(); // 使用主模型

        if (cfKey == null || cfKey.isEmpty()) {
            throw new IOException("未配置 CloudFlare API Key");
        }

        String url = buildCloudflareApiUrl("chat/completions");

        // 构建消息数组
        JsonArray messagesArray = new JsonArray();

        // system 消息
        JsonObject systemMsg = new JsonObject();
        systemMsg.addProperty("role", "system");
        systemMsg.addProperty("content", "Title labeling task. Output ONLY: {\"title\": \"topic summary\"}. Describe the TOPIC of the message, do NOT repeat it. Same language.");
        messagesArray.add(systemMsg);

        // user 消息
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", "Label this: " + firstMessage);
        messagesArray.add(userMsg);

        // 构建请求体
        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.add("messages", messagesArray);
        bodyJson.addProperty("temperature", 0.3);

        String bodyString = gson.toJson(bodyJson);

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[标题生成] 请求体: " + bodyString);
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + cfKey)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = sendWithRetry(request);
            String responseBody = response.body();

            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[标题生成] 响应 (" + response.statusCode() + "): " + responseBody);
            }

            if (response.statusCode() != 200) {
                plugin.getLogger().warning("[标题生成] CloudFlare API 错误: " + response.statusCode());
                throw new IOException("标题生成失败: " + response.statusCode());
            }

            return parseTitleFromResponse(responseBody);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("标题生成被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 使用 OpenAI 兼容 API 生成标题（单次尝试，使用主模型）
     */
    private String generateTitleFromOpenAI(String firstMessage) throws IOException {
        return generateTitleFromOpenAI(
                firstMessage,
                plugin.getConfigManager().getOpenAiApiUrl(),
                plugin.getConfigManager().getOpenAiApiKey(),
                plugin.getConfigManager().getOpenAiModel());
    }

    /**
     * DeepSeek 标题生成：与 OpenAI 兼容请求同构，换官方端点与 deepseek 段配置
     */
    private String generateTitleFromDeepSeek(String firstMessage) throws IOException {
        String apiKey = plugin.getConfigManager().getDeepSeekApiKey();
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("未配置 DeepSeek API Key");
        }
        return generateTitleFromOpenAI(firstMessage, "https://api.deepseek.com/chat/completions",
                apiKey, plugin.getConfigManager().getDeepSeekModel());
    }

    /** DeepSeek 标题重试循环（与 OpenAI 路径同构） */
    private String generateTitleWithDeepSeek(String firstMessage) throws IOException {
        int maxRetries = 4;
        boolean reachedApi = false;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                String title = generateTitleFromDeepSeek(firstMessage);
                if (title != null) {
                    return title;
                }
                reachedApi = true;
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试 JSON 解析失败");
            } catch (Exception e) {
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试失败: " + e.getMessage());
            }
        }

        if (reachedApi) {
            return "";
        }
        return null;
    }

    /** Anthropic 标题重试循环（与 DeepSeek 路径同构） */
    private String generateTitleWithAnthropic(String firstMessage) throws IOException {
        int maxRetries = 4;
        boolean reachedApi = false;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                String title = generateTitleFromAnthropic(firstMessage);
                if (title != null) {
                    return title;
                }
                reachedApi = true;
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试 JSON 解析失败");
            } catch (Exception e) {
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试失败: " + e.getMessage());
            }
        }

        if (reachedApi) {
            return "";
        }
        return null;
    }

    /**
     * Anthropic Messages 协议标题生成：system 走顶层字段，max_tokens 协议必填
     */
    private String generateTitleFromAnthropic(String firstMessage) throws IOException {
        String apiKey = plugin.getConfigManager().getAnthropicApiKey();
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("未配置 Anthropic API Key");
        }
        String apiUrl = buildAnthropicApiUrl(plugin.getConfigManager().getAnthropicApiUrl());
        String model = plugin.getConfigManager().getAnthropicModel();

        JsonArray messagesArray = new JsonArray();
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", "Label this: " + firstMessage);
        messagesArray.add(userMsg);

        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.addProperty("max_tokens", Math.min(1024, plugin.getConfigManager().getAnthropicMaxTokens()));
        bodyJson.addProperty("system", "Title labeling task. Output ONLY: {\"title\": \"topic summary\"}. Describe the TOPIC of the message, do NOT repeat it. Same language.");
        bodyJson.add("messages", messagesArray);
        bodyJson.addProperty("temperature", 0.3);

        String bodyString = gson.toJson(bodyJson);
        return postTitleRequest(apiUrl, anthropicHeaders(apiKey), bodyString);
    }

    /** Responses 标题重试循环（与 DeepSeek 路径同构） */
    private String generateTitleWithResponses(String firstMessage) throws IOException {
        int maxRetries = 4;
        boolean reachedApi = false;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                String title = generateTitleFromResponses(firstMessage);
                if (title != null) {
                    return title;
                }
                reachedApi = true;
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试 JSON 解析失败");
            } catch (Exception e) {
                plugin.getLogger().warning("[标题生成] 第 " + attempt + " 次尝试失败: " + e.getMessage());
            }
        }

        if (reachedApi) {
            return "";
        }
        return null;
    }

    /**
     * OpenAI Responses 协议标题生成：system 走 instructions，消息走 input
     */
    private String generateTitleFromResponses(String firstMessage) throws IOException {
        String apiKey = plugin.getConfigManager().getOpenAiApiKey();
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("未配置 OpenAI API Key");
        }
        String apiUrl = buildResponsesApiUrl(plugin.getConfigManager().getOpenAiApiUrl());
        String model = plugin.getConfigManager().getOpenAiModel();

        JsonArray messagesArray = new JsonArray();
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", "Label this: " + firstMessage);
        messagesArray.add(userMsg);

        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.addProperty("instructions", "Title labeling task. Output ONLY: {\"title\": \"topic summary\"}. Describe the TOPIC of the message, do NOT repeat it. Same language.");
        bodyJson.add("input", messagesArray);
        bodyJson.addProperty("max_output_tokens", 1000);
        bodyJson.addProperty("temperature", 0.3);

        String bodyString = gson.toJson(bodyJson);
        return postTitleRequest(apiUrl, bearerHeaders(apiKey), bodyString);
    }

    /** 标题请求公共发送层：发 POST，非 200 抛错，200 交给 parseTitleFromResponse */
    private String postTitleRequest(String apiUrl, java.util.Map<String, String> headers, String bodyString) throws IOException {
        try {
            HttpRequest request = buildPostRequest(apiUrl, headers, bodyString);
            HttpResponse<String> response = sendWithRetry(request);
            String responseBody = response.body();

            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[标题生成] 响应 (" + response.statusCode() + "): " + responseBody);
            }

            if (response.statusCode() != 200) {
                plugin.getLogger().warning("[标题生成] API 错误: " + response.statusCode());
                throw new IOException("标题生成失败: " + response.statusCode());
            }

            return parseTitleFromResponse(responseBody);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("标题生成被中断: " + e.getMessage(), e);
        }
    }

    private String generateTitleFromOpenAI(String firstMessage, String apiUrl, String apiKey, String model) throws IOException {
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("未配置 OpenAI API Key");
        }

        // 自动补全 API 路径
        if (!apiUrl.contains("/chat/completions")) {
            if (apiUrl.endsWith("/")) {
                apiUrl += "chat/completions";
            } else {
                apiUrl += "/chat/completions";
            }
        }

        // 构建消息数组
        JsonArray messagesArray = new JsonArray();

        // system 消息
        JsonObject systemMsg = new JsonObject();
        systemMsg.addProperty("role", "system");
        systemMsg.addProperty("content", "Title labeling task. Output ONLY: {\"title\": \"topic summary\"}. Describe the TOPIC of the message, do NOT repeat it. Same language.");
        messagesArray.add(systemMsg);

        // user 消息
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", "Label this: " + firstMessage);
        messagesArray.add(userMsg);

        // 构建请求体
        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.add("messages", messagesArray);
        bodyJson.addProperty("temperature", 0.3);

        String bodyString = gson.toJson(bodyJson);

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[标题生成] 请求体: " + bodyString);
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = sendWithRetry(request);
            String responseBody = response.body();

            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[标题生成] 响应 (" + response.statusCode() + "): " + responseBody);
            }

            if (response.statusCode() != 200) {
                plugin.getLogger().warning("[标题生成] OpenAI API 错误: " + response.statusCode());
                throw new IOException("标题生成失败: " + response.statusCode());
            }

            return parseTitleFromResponse(responseBody);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("标题生成被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 从 API 响应中解析标题
     * 支持多种格式：JSON、key-value、纯文本
     * @return 标题，如果完全失败返回 null
     */
    private String parseTitleFromResponse(String responseBody) {
        JsonObject responseJson = gson.fromJson(responseBody, JsonObject.class);
        AIResponse aiResponse = responseParser.parseResponse(responseJson);

        if (aiResponse == null || aiResponse.getContent() == null) {
            plugin.getLogger().warning("[标题生成] AI 响应内容为 null");
            return null;
        }

        String content = aiResponse.getContent().trim();

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[标题生成] AI 原始返回 (" + content.length() + " chars): " + content);
        }

        // 如果内容为空，返回 null
        if (content.isEmpty()) {
            plugin.getLogger().warning("[标题生成] AI 返回空内容");
            return null;
        }

        // 从最后一个 JSON 中提取 title（避免思考过程中的示例）
        try {
            // 找所有 JSON 块，取最后一个
            int lastJsonStart = content.lastIndexOf("{");
            int lastJsonEnd = content.lastIndexOf("}");
            if (lastJsonStart >= 0 && lastJsonEnd > lastJsonStart) {
                String jsonStr = content.substring(lastJsonStart, lastJsonEnd + 1);
                JsonObject titleJson = gson.fromJson(jsonStr, JsonObject.class);
                if (titleJson.has("title")) {
                    String title = titleJson.get("title").getAsString().trim();
                    // 截取前30个字符
                    if (title.length() > 30) {
                        title = title.substring(0, 30);
                    }
                    if (plugin.getConfigManager().isDebug()) {
                        plugin.getLogger().info("[标题生成] 从最后一个 JSON 提取成功: " + title);
                    }
                    return title;
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[标题生成] JSON 解析失败: " + e.getMessage());
        }

        plugin.getLogger().warning("[标题生成] 未找到有效的 JSON 标题");
        return null;
    }

    /**
     * 使用流式输出进行对话（默认保留模型思考）
     * @param player 玩家
     * @param session 对话会话
     * @param systemPrompts 多条系统提示消息（按稳定度排列）
     * @param streamingHandler 流式处理器
     * @return 完整的响应文本
     */
    public String chatStreaming(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts, StreamingHandler streamingHandler) throws IOException {
        return chatStreaming(player, session, systemPrompts, streamingHandler, false);
    }

    /**
     * 使用流式输出进行对话
     * @param player 玩家
     * @param session 对话会话
     * @param systemPrompts 多条系统提示消息（按稳定度排列）
     * @param streamingHandler 流式处理器
     * @param noThinking true 表示降级重试：附加 enable_thinking=false 让思考模型跳过内心戏直接回答
     *                   （仅用于"思考循环"兜底，正常请求必须保持 false 以保留模型能力）
     * @return 完整的响应文本
     */
    public String chatStreaming(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts, StreamingHandler streamingHandler, boolean noThinking) throws IOException {
        checkConfigLoaded();

        if (plugin.getConfigManager().isFancyConsoleAi()) {
            return chatStreamingWithFancyConsole(player, session, systemPrompts, streamingHandler, noThinking);
        }
        if (plugin.getConfigManager().isDeepSeekAi()) {
            return chatStreamingWithDeepSeek(player, session, systemPrompts, streamingHandler, noThinking);
        }
        if (plugin.getConfigManager().isAnthropicAi()) {
            return chatStreamingWithAnthropic(player, session, systemPrompts, streamingHandler);
        }
        if ("openai".equalsIgnoreCase(plugin.getConfigManager().getProvider())) {
            return chatStreamingWithOpenAI(player, session, systemPrompts, streamingHandler);
        }
        return chatStreamingWithCloudFlare(player, session, systemPrompts, streamingHandler, noThinking);
    }

    /**
     * 使用 FancyConsole 进行流式对话（OpenAI 兼容格式）
     */
    private String chatStreamingWithFancyConsole(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts, StreamingHandler streamingHandler, boolean noThinking) throws IOException {
        String apiUrl = plugin.getConfigManager().getFancyApiUrl();
        String apiKey = plugin.getFancyConsoleManager().getApiKey();
        String model = plugin.getConfigManager().getFancyModel();

        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("§zFancyHelper§b§r §7> §c未绑定 API Key。请先使用 /fancyhelper bind <API Key> 绑定。");
        }

        if (!apiUrl.contains("/v1/chat/completions")) {
            if (apiUrl.endsWith("/")) {
                apiUrl += "v1/chat/completions";
            } else {
                apiUrl += "/v1/chat/completions";
            }
        }

        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, false);

        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.add("messages", messagesArray);
        // max_tokens 不能超过模型上下文窗口 - 输入token，否则模型会拒绝请求。
        // 各模型对 max_tokens 还有独立上限（常见 65536），统一钳制避免超限。
        int contextLimit = plugin.getConfigManager().getContextWindowLimit();
        int estimatedInput = DialogueSession.calculateTokens(gson.toJson(messagesArray));
        int maxTokens = Math.max(contextLimit - estimatedInput, 1024);
        maxTokens = Math.min(maxTokens, 65536);
        bodyJson.addProperty("max_tokens", maxTokens);
        bodyJson.addProperty("stream", true);
        attachTemperature(bodyJson);
        attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.CHAT_COMPLETIONS);
        attachThinkingControl(bodyJson, model, noThinking, true);

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[FancyConsole Streaming] 请求: " + apiUrl + " 模型: " + model);
        }

        // FancyConsole 是 OpenAI 兼容格式，复用相同的流式处理逻辑
        String bodyString = gson.toJson(bodyJson);
        logRequestFormatted(session, bodyString);

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                    .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<InputStream> response = sendWithRetryStream(request, HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() != 200) {
                String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                // 400/422 且携带 chat_template_kwargs（降级关思考参数）被上游拒绝时：
                // 剥掉该字段重试一次，避免代理不认该参数导致降级请求直接失败
                if ((response.statusCode() == 400 || response.statusCode() == 422)
                        && bodyJson.has("chat_template_kwargs")) {
                    plugin.getLogger().warning("[FancyConsole Streaming] 上游拒绝 chat_template_kwargs ("
                            + response.statusCode() + ")，剥掉该字段重试一次");
                    bodyJson.remove("chat_template_kwargs");
                    String retryBody = gson.toJson(bodyJson);
                    HttpRequest retryRequest = HttpRequest.newBuilder()
                            .uri(URI.create(apiUrl))
                            .header("Authorization", "Bearer " + apiKey)
                            .header("Content-Type", "application/json; charset=utf-8")
                            .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                            .POST(HttpRequest.BodyPublishers.ofString(retryBody, StandardCharsets.UTF_8))
                            .build();
                    HttpResponse<InputStream> retryResponse = sendWithRetryStream(retryRequest, HttpResponse.BodyHandlers.ofInputStream());
                    if (retryResponse.statusCode() != 200) {
                        String retryError = new String(retryResponse.body().readAllBytes(), StandardCharsets.UTF_8);
                        throw new IOException("FancyConsole 流式请求失败: " + retryResponse.statusCode() + " - " + retryError);
                    }
                    return streamingHandler.processStream(retryResponse);
                }
                throw new IOException("FancyConsole 流式请求失败: " + response.statusCode() + " - " + errorBody);
            }

            String fullText = streamingHandler.processStream(response);
            return fullText;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("流式调用被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 使用 OpenAI 兼容 API 进行流式对话
     */
    private String chatStreamingWithOpenAI(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts, StreamingHandler streamingHandler) throws IOException {
        String apiUrl = plugin.getConfigManager().getOpenAiApiUrl();
        String apiKey = plugin.getConfigManager().getOpenAiApiKey();
        String model = plugin.getConfigManager().getOpenAiModel();
        // openai.protocol: responses 时走 Responses API 构建（chat-completions 为默认，行为与旧版一致）
        if (plugin.getConfigManager().isOpenAiResponsesProtocol()) {
            return chatStreamingWithResponsesCompat(player, session, systemPrompts, streamingHandler, apiUrl, apiKey, model);
        }
        return chatStreamingWithOpenAICompat(player, session, systemPrompts, streamingHandler, apiUrl, apiKey, model);
    }

    /**
     * OpenAI Responses API 流式对话（openai.provider 且 protocol=responses 时使用）
     */
    private String chatStreamingWithResponsesCompat(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts,
                                                    StreamingHandler streamingHandler, String apiUrl, String apiKey, String model) throws IOException {
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("错误: 请先在配置文件中设置 openai.api_key。");
        }
        if (model == null || model.isEmpty()) {
            model = "gpt-4o";
        }

        apiUrl = buildResponsesApiUrl(apiUrl);
        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 使用 OpenAI Responses API (流式): " + apiUrl + " 模型: " + model);
        }

        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, false);
        JsonObject bodyJson = buildResponsesBody(messagesArray, model, true, sessionPromptCacheKey(session));
        attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.RESPONSES);

        String bodyString = gson.toJson(bodyJson);

        // 记录系统提示词和请求（流式模式下也需要）
        logRequestFormatted(session, bodyString);

        try {
            HttpRequest request = buildPostRequest(apiUrl, bearerHeaders(apiKey), bodyString);
            HttpResponse<InputStream> response = sendWithRetryStream(request, HttpResponse.BodyHandlers.ofInputStream());

            // 部分 Responses 兼容网关不认 prompt_cache_key：去掉后重试一次
            if ((response.statusCode() == 400 || response.statusCode() == 422) && bodyJson.has("prompt_cache_key")) {
                String firstError = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                plugin.getLogger().warning("[AI] 上游拒绝 prompt_cache_key (" + response.statusCode() + ")，去掉后重试: "
                        + (firstError.length() > 200 ? firstError.substring(0, 200) : firstError));
                bodyJson.remove("prompt_cache_key");
                bodyString = gson.toJson(bodyJson);
                HttpRequest retryRequest = buildPostRequest(apiUrl, bearerHeaders(apiKey), bodyString);
                response = sendWithRetryStream(retryRequest, HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() != 200) {
                    String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                    throw new IOException("Responses 流式请求失败: " + response.statusCode() + " - " + errorBody);
                }
                return streamingHandler.processStream(response);
            }

            if (response.statusCode() != 200) {
                String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                throw new IOException("Responses 流式请求失败: " + response.statusCode() + " - " + errorBody);
            }

            return streamingHandler.processStream(response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("流式调用被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 使用 Anthropic Messages 协议进行流式对话（官方 Claude API 或任意兼容网关）
     */
    private String chatStreamingWithAnthropic(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts,
                                              StreamingHandler streamingHandler) throws IOException {
        String apiUrl = buildAnthropicApiUrl(plugin.getConfigManager().getAnthropicApiUrl());
        String apiKey = plugin.getConfigManager().getAnthropicApiKey();
        String model = plugin.getConfigManager().getAnthropicModel();

        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("§zFancyHelper§b§r §7> §f请先在配置文件中设置 anthropic.api_key。");
        }
        if (model == null || model.isEmpty()) {
            model = "claude-sonnet-4-5";
            plugin.getLogger().warning("[AI] Anthropic 模型名称为空，已回退到默认值: " + model);
        }

        if (plugin.getConfigManager().isDebug()) {
            plugin.getLogger().info("[AI 请求] 使用 Anthropic Messages API (流式): " + apiUrl + " 模型: " + model);
        }

        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, false);
        JsonObject bodyJson = buildAnthropicBody(messagesArray, model, true, true);
        attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.ANTHROPIC);

        String bodyString = gson.toJson(bodyJson);

        // 记录系统提示词和请求（流式模式下也需要）
        logRequestFormatted(session, bodyString);

        try {
            HttpRequest request = buildPostRequest(apiUrl, anthropicHeaders(apiKey), bodyString);
            HttpResponse<InputStream> response = sendWithRetryStream(request, HttpResponse.BodyHandlers.ofInputStream());

            // 第三方 Anthropic 协议实现可能不认 cache_control：去掉缓存断点重试一次
            if ((response.statusCode() == 400 || response.statusCode() == 422) && bodyString.contains("cache_control")) {
                String firstError = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                plugin.getLogger().warning("[AI] 上游拒绝 cache_control (" + response.statusCode() + ")，去掉缓存断点重试: "
                        + (firstError.length() > 200 ? firstError.substring(0, 200) : firstError));
                bodyJson = buildAnthropicBody(messagesArray, model, true, false);
                attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.ANTHROPIC);
                bodyString = gson.toJson(bodyJson);
                HttpRequest retryRequest = buildPostRequest(apiUrl, anthropicHeaders(apiKey), bodyString);
                response = sendWithRetryStream(retryRequest, HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() != 200) {
                    String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                    throw new IOException("Anthropic 流式请求失败: " + response.statusCode() + " - " + errorBody);
                }
                return streamingHandler.processStream(response);
            }

            if (response.statusCode() != 200) {
                String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                throw new IOException("Anthropic 流式请求失败: " + response.statusCode() + " - " + errorBody);
            }

            return streamingHandler.processStream(response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("流式调用被中断: " + e.getMessage(), e);
        }
    }

    /** DeepSeek 流式对话（OpenAI 兼容流式，换官方端点与 deepseek 段配置） */
    private String chatStreamingWithDeepSeek(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts, StreamingHandler streamingHandler, boolean noThinking) throws IOException {
        String apiKey = plugin.getConfigManager().getDeepSeekApiKey();
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("§zFancyHelper§b§r §7> §f请先设置 DeepSeek API Key（游戏内执行 /fancy init，或在 config.yml 填写 deepseek.api_key）。");
        }
        return chatStreamingWithOpenAICompat(player, session, systemPrompts, streamingHandler,
                "https://api.deepseek.com/chat/completions",
                apiKey, plugin.getConfigManager().getDeepSeekModel(), noThinking);
    }

    private String chatStreamingWithOpenAICompat(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts, StreamingHandler streamingHandler,
                                                 String apiUrl, String apiKey, String model) throws IOException {
        return chatStreamingWithOpenAICompat(player, session, systemPrompts, streamingHandler,
                apiUrl, apiKey, model, false);
    }

    /**
     * @param disableThinking 思考循环降级重试的第 3 档：DeepSeek 官方通过
     *                        {@code "thinking": {"type": "disabled"}} 关闭思考模式
     *                        （https://api-docs.deepseek.com/zh-cn/guides/thinking_mode）。
     *                        此前该标志在 provider 分发处被丢弃，降级轮与上一轮完全相同。
     */
    private String chatStreamingWithOpenAICompat(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts, StreamingHandler streamingHandler,
                                                 String apiUrl, String apiKey, String model, boolean disableThinking) throws IOException {
        if (apiKey == null || apiKey.isEmpty()) {
            throw new IOException("错误: 请先在配置文件中设置 openai.api_key。");
        }

        if (model == null || model.isEmpty()) {
            model = "gpt-4o";
        }

        if (!apiUrl.contains("/chat/completions")) {
            if (apiUrl.contains("aliyuncs.com")) {
                apiUrl += apiUrl.endsWith("/") ? "compatible-mode/v1/chat/completions" : "/compatible-mode/v1/chat/completions";
            } else {
                apiUrl += apiUrl.endsWith("/") ? "chat/completions" : "/chat/completions";
            }
        }

        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, true);

        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.add("messages", messagesArray);
        bodyJson.addProperty("max_tokens", 10000);
        bodyJson.addProperty("stream", true);
        attachTemperature(bodyJson);
        attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.CHAT_COMPLETIONS);
        if (disableThinking) {
            // 第 3 档降级：关闭思考，让循环的「内心戏」不再续命
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "disabled");
            bodyJson.add("thinking", thinking);
        }

        String bodyString = gson.toJson(bodyJson);

        // 记录系统提示词和请求（流式模式下也需要）
        logRequestFormatted(session, bodyString);

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                    .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<InputStream> response = sendWithRetryStream(request, HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() != 200) {
                String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                // 特殊处理 Content Exists Risk（内容风控）
                if (response.statusCode() == 400 && errorBody.contains("Content Exists Risk")) {
                    plugin.getLogger().warning("[AI 错误] 对话内容触发了内容风控 (Content Exists Risk)");
                    throw new IOException("§zFancyHelper§b§r §7> §f对话内容触发了风控，请新建对话后重试");
                }
                throw new IOException("流式请求失败: " + response.statusCode() + " - " + errorBody);
            }

            String fullText = streamingHandler.processStream(response);
            return fullText;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("流式调用被中断: " + e.getMessage(), e);
        }
    }

    /**
     * 使用 CloudFlare Workers AI 进行流式对话
     */
    private String chatStreamingWithCloudFlare(org.bukkit.entity.Player player, DialogueSession session, List<String> systemPrompts, StreamingHandler streamingHandler, boolean noThinking) throws IOException {
        String cfKey = plugin.getConfigManager().getCloudflareCfKey();
        String model = plugin.getConfigManager().getCloudflareModel();

        if (cfKey == null || cfKey.isEmpty()) {
            throw new IOException("错误: 请先在配置文件中设置 CloudFlare cf_key。");
        }

        if (model == null || model.isEmpty()) {
            model = "@cf/openai/gpt-oss-120b";
        }

        String endpoint = model.contains("gpt-oss") ? "responses" : "chat/completions";
        String url;
        try {
            url = buildCloudflareApiUrl(endpoint);
        } catch (IOException e) {
            plugin.getCloudErrorReport().report(e);
            throw e;
        }

        boolean useResponsesApi = model.contains("gpt-oss");

        JsonArray messagesArray = buildMessagesArray(player, session, systemPrompts, false);

        JsonObject bodyJson = new JsonObject();
        bodyJson.addProperty("model", model);
        bodyJson.addProperty("max_tokens", 10000);
        attachTemperature(bodyJson);
        attachThinkingControl(bodyJson, model, noThinking, false);

        if (useResponsesApi) {
            // gpt-oss 模型通过 Responses API 不支持流式，走非流式请求
            bodyJson.add("input", messagesArray);
            JsonObject reasoning = new JsonObject();
            reasoning.addProperty("effort", "medium");
            reasoning.addProperty("summary", "detailed");
            bodyJson.add("reasoning", reasoning);
            // Responses 格式 tools（gpt-oss 走非流式，非流式响应天然带完整 function_call）
            attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.RESPONSES);
        } else {
            bodyJson.addProperty("stream", true);
            bodyJson.add("messages", messagesArray);
            attachNativeTools(bodyJson, player, session, model, org.YanPl.manager.ToolRegistry.ToolFormat.CHAT_COMPLETIONS);
            if (model.contains("gpt") || model.contains("o1") || model.contains("deepseek-reasoner")) {
            }
        }

        String bodyString = gson.toJson(bodyJson);

        // 记录系统提示词和请求（流式模式下也需要）
        logRequestFormatted(session, bodyString);

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + cfKey)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                    .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                    .build();

            if (useResponsesApi) {
                // gpt-oss 模型使用非流式请求，通过 responseParser 解析
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    // 特殊处理 Content Exists Risk（内容风控）
                    if (response.statusCode() == 400 && response.body() != null && response.body().contains("Content Exists Risk")) {
                        plugin.getLogger().warning("[AI 错误] 对话内容触发了内容风控 (Content Exists Risk)");
                        throw new IOException("§zFancyHelper§b§r §7> §f对话内容触发了风控，请新建对话后重试");
                    }
                    if (response.statusCode() == 429) {
                        throw new IOException(getCloudflare429Message());
                    }
                    throw new IOException("非流式请求失败: " + response.statusCode() + " - " + response.body());
                }
                JsonObject responseJson = gson.fromJson(response.body(), JsonObject.class);
                AIResponse aiResponse = responseParser.parseResponse(responseJson);
                String fullText = aiResponse != null ? aiResponse.getContent() : "";
                // 非流式回放必须把结构化 tool_calls 一并交给 handler：下游只从
                // getNativeToolCalls() 取调用，只回放正文会让工具调用静默丢失
                streamingHandler.feedCompletedResponse(fullText,
                        aiResponse != null ? aiResponse.getToolCalls() : null);
                return fullText;
            }

            HttpResponse<InputStream> response = sendWithRetryStream(request, HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() != 200) {
                String errorBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                // 特殊处理 Content Exists Risk（内容风控）
                if (response.statusCode() == 400 && errorBody.contains("Content Exists Risk")) {
                    plugin.getLogger().warning("[AI 错误] 对话内容触发了内容风控 (Content Exists Risk)");
                    throw new IOException("§zFancyHelper§b§r §7> §f对话内容触发了风控，请新建对话后重试");
                }
                if (response.statusCode() == 429) {
                    throw new IOException(getCloudflare429Message());
                }
                // 400/422 且携带 chat_template_kwargs（降级关思考参数）被上游拒绝时：
                // 剥掉该字段重试一次，避免上游不认该参数导致降级请求直接失败
                if ((response.statusCode() == 400 || response.statusCode() == 422)
                        && bodyJson.has("chat_template_kwargs")) {
                    plugin.getLogger().warning("[AI] 上游拒绝 chat_template_kwargs (" + response.statusCode() + ")，剥掉该字段重试一次");
                    bodyJson.remove("chat_template_kwargs");
                    String retryBody = gson.toJson(bodyJson);
                    HttpRequest retryRequest = HttpRequest.newBuilder()
                            .uri(URI.create(url))
                            .header("Authorization", "Bearer " + cfKey)
                            .header("Content-Type", "application/json; charset=utf-8")
                            .timeout(Duration.ofSeconds(plugin.getConfigManager().getApiTimeoutSeconds()))
                            .POST(HttpRequest.BodyPublishers.ofString(retryBody, StandardCharsets.UTF_8))
                            .build();
                    HttpResponse<InputStream> retryResponse = sendWithRetryStream(retryRequest, HttpResponse.BodyHandlers.ofInputStream());
                    if (retryResponse.statusCode() != 200) {
                        String retryError = new String(retryResponse.body().readAllBytes(), StandardCharsets.UTF_8);
                        throw new IOException("流式请求失败: " + retryResponse.statusCode() + " - " + retryError);
                    }
                    return streamingHandler.processStream(retryResponse);
                }
                throw new IOException("流式请求失败: " + response.statusCode() + " - " + errorBody);
            }

            String fullText = streamingHandler.processStream(response);
            return fullText;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("流式调用被中断: " + e.getMessage(), e);
        }
    }
}
