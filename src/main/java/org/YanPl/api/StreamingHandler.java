package org.YanPl.api;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.YanPl.FancyHelper;
import org.YanPl.model.NativeToolCall;
import org.bukkit.entity.Player;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * 流式输出处理器
 * 负责解析SSE格式的AI响应，并以视觉宽度为缓冲单位发送给玩家
 *
 * 改进: 增强异常处理、线程安全性和流取消机制
 */
public class StreamingHandler {
    private static final int MAX_LINE_WIDTH = 55;  // 视觉宽度阈值（中文字符=2，英文字符=1）
    private static final long READ_POLL_INTERVAL_MS = 100;  // 读取超时轮询间隔
    // 思考循环检测改为"重复检测"：不再按思考字符数/时长预算截断（长思考是正常现象，
    // 早前 THINKING_BUDGET=4000 会把"思考 4004 字符、10s 即出正文"的正常请求误判为循环）。
    // 真正的循环特征是"反复输出同一段内心戏"——累积的 thoughtContent 尾部由同一单元
    // 连续重复构成，判定逻辑见 ReasoningLoopDetector。
    // 每隔这么多字符增长才重查一次，避免每个 reasoning delta 都做尾部全量扫描。
    private static final int LOOP_CHECK_INTERVAL = 64;

    private final FancyHelper plugin;
    private final StringBuffer buffer;  // 线程安全的 StringBuffer 替代 StringBuilder
    private final StringBuilder thoughtContent;  // 累积思考内容（reasoning_content）
    private final AtomicBoolean isCancelled;
    private final Gson gson;
    private volatile Consumer<String> onChunkCallback;
    private volatile Consumer<String> onCompleteCallback;
    private volatile Consumer<Throwable> onErrorCallback;
    private volatile Consumer<String> onReasoningCallback;      // 思考内容逐片回调
    private volatile Consumer<Long> onReasoningCompleteCallback;  // 思考结束回调，参数为思考耗时ms
    private volatile BiConsumer<Long, Long> onUsageTokens;        // API 返回的 token 用量回调 (input, output)
    private volatile BiConsumer<Long, Long> onCacheStats;          // 上下文缓存命中/未命中统计回调 (hit, miss)
    private volatile boolean errorOccurred = false;
    private long reasoningStartTime = -1;       // 第一个 reasoning token 的时间戳
    private boolean reasoningJustCompleted = false;  // 本次 extractTextFromSSE 是否刚完成思考
    private boolean reasoningCompleteFired = false;  // 是否已触发过思考结束回调
    private volatile boolean reasoningLoopDetected = false;  // 思考内容出现重复循环（反复输出同一段内心戏）已被中断
    private volatile boolean toolCallDetected = false;  // 是否已检测到 # 工具调用标记
    private final Logger logger;
    private final int readTimeoutSeconds;  // 流式读取超时秒数
    private long pendingUsageInput = 0;    // 流中最后一次出现的 usage 输入 token（累计值）
    private long pendingUsageOutput = 0;   // 流中最后一次出现的 usage 输出 token（累计值）
    private long pendingUsageCacheHit = 0;   // 流中最后一次出现的 usage 缓存命中 token（DeepSeek 等提供）
    private long pendingUsageCacheMiss = 0;  // 流中最后一次出现的 usage 缓存未命中 token
    private boolean usageSeen = false;     // 本次流是否出现过非零 usage
    // 本次流的结束原因，统一到 OpenAI 的 finish_reason 语义：
    // stop / length（达到 max_tokens 或上下文上限）/ tool_calls / content_filter / insufficient_system_resource 等；
    // 流未给出时为 null。此前流式路径不记录它，日志里写死 "stop"，输出被截断时上层无从得知。
    private volatile String streamFinishReason = null;
    // 上游在流中途以数据帧报错的内容（Anthropic 的 error 事件、Responses 的 error/response.failed、
    // 部分网关的 {"error":...}）。非 null 表示本次流失败：processStream 结束时抛出，不把半截回复当正常完成。
    private volatile String streamError = null;

    // 原生函数调用（Native Function Calling）累加器
    // 流式 tool_calls 跨多个 SSE delta 分片到达：id+name 在首个 delta，arguments 是后续 delta 的 JSON 片段
    // 按 tool_call id 归并（CF gemma 流式并行调用共享同一 index，按 index 会导致合并丢失）
    private final Map<String, ToolCallAccum> nativeToolAccum = new LinkedHashMap<>();
    private List<NativeToolCall> nativeToolCalls = List.of();
    // 当前活跃 tool_call 的 key：CF gemma 的参数分片不带 id/index 归属，顺序路由到它
    private String currentToolCallKey;
    // 官方 Responses 流里已收到过增量的正文段（output_index:content_index）：
    // 其后的 output_text.done 带的是这一段的完整副本，不能再当增量追加
    private final Set<String> responsesTextDeltaSeen = new HashSet<>();

    /** 流式 tool_call 的跨 delta 累加单元。 */
    public record ToolCallAccum(int index, String id, String name, StringBuilder arguments) {
    }
    
    /**
     * 创建流式输出处理器
     * @param plugin 插件实例
     * @param player 目标玩家
     */
    public StreamingHandler(FancyHelper plugin, Player player) {
        this.plugin = plugin;
        this.buffer = new StringBuffer();  // 线程安全的 StringBuffer
        this.thoughtContent = new StringBuilder();
        this.isCancelled = new AtomicBoolean(false);
        this.errorOccurred = false;
        this.gson = new Gson();
        this.logger = plugin.getLogger();
        // 钳制下限，避免配置为 0/负数时看门狗立即触发
        this.readTimeoutSeconds = Math.max(1, plugin.getConfigManager().getApiTimeoutSeconds());
    }
    
    /**
     * 设置数据块回调（每收到32字触发一次）
     * @param callback 回调函数，参数为文本片段
     */
    public void setOnChunkCallback(Consumer<String> callback) {
        this.onChunkCallback = callback;
    }
    
    /**
     * 设置完成回调
     * @param callback 回调函数，参数为完整文本
     */
    public void setOnCompleteCallback(Consumer<String> callback) {
        this.onCompleteCallback = callback;
    }
    
    /**
     * 设置错误回调
     * @param callback 回调函数，参数为异常
     */
    public void setOnErrorCallback(Consumer<Throwable> callback) {
        this.onErrorCallback = callback;
    }

    /**
     * 设置思考内容逐片回调（每收到一段 reasoning_content 时触发）
     * @param callback 回调函数，参数为思考内容文本片段
     */
    public void setOnReasoningCallback(Consumer<String> callback) {
        this.onReasoningCallback = callback;
    }

    /**
     * 设置思考结束回调（当 reasoning_content 切换到 content 时触发）
     * @param callback 回调函数，参数为思考耗时毫秒
     */
    public void setOnReasoningCompleteCallback(Consumer<Long> callback) {
        this.onReasoningCompleteCallback = callback;
    }

    /**
     * 设置 API token 用量回调（当 SSE 尾部出现 usage 字段时触发）
     * @param callback 回调函数，参数为 (inputTokens, outputTokens)
     */
    public void setOnUsageTokens(BiConsumer<Long, Long> callback) {
        this.onUsageTokens = callback;
    }

    /**
     * 设置上下文缓存统计回调（缓存命中/未命中 token 数）。
     * 用于把每次请求的缓存命中率写入会话对话日志，而不是刷服务器控制台。
     */
    public void setOnCacheStats(BiConsumer<Long, Long> callback) {
        this.onCacheStats = callback;
    }

    /**
     * 获取累积的思考内容（来自 reasoning_content 字段）
     * @return 思考内容字符串
     */
    public String getThoughtContent() {
        return thoughtContent.toString();
    }

    /**
     * 获取本次流式响应中解析出的原生函数调用列表（跨 delta 累加完成后的最终结果）。
     * 注意：仅当流结束、finalizeNativeToolCalls() 已调用后才完整；流中途调用可能为空。
     * @return 不可变的 NativeToolCall 列表
     */
    public List<NativeToolCall> getNativeToolCalls() {
        return nativeToolCalls;
    }

    /**
     * 本次流的结束原因（统一到 OpenAI 的 finish_reason 语义）。
     * length = 达到 max_tokens 或上下文上限被截断；content_filter = 被内容安全策略拦截；
     * insufficient_system_resource = 上游推理资源不足被打断；流未给出时为 null。
     */
    public String getFinishReason() {
        return streamFinishReason;
    }

    /** 本次流是否因达到长度上限被截断（finish_reason=length）。 */
    public boolean isTruncated() {
        return "length".equals(streamFinishReason);
    }

    /** 记录结束原因：三种协议各自的终止信号都归并到这里，后到的非空值覆盖。 */
    private void recordFinishReason(String finishReason) {
        if (finishReason != null && !finishReason.isEmpty()) {
            streamFinishReason = finishReason;
        }
    }

    /**
     * 解析 Anthropic 的 usage。input_tokens 不含缓存命中，总输入 = input + cache_creation + cache_read。
     * message_start 只带初始值，最终用量以最后一条 message_delta 为准，所以各字段出现即覆盖。
     * 上游根本不报缓存字段（未实现 prompt caching 的兼容端点）时不记命中统计，避免每轮都刷一条 0%。
     */
    private void applyAnthropicUsage(JsonObject usage) {
        boolean seen = false;
        if (usage.has("input_tokens") && !usage.get("input_tokens").isJsonNull()) {
            long in = usage.get("input_tokens").getAsLong();
            boolean hasWrite = usage.has("cache_creation_input_tokens")
                    && !usage.get("cache_creation_input_tokens").isJsonNull();
            boolean hasRead = usage.has("cache_read_input_tokens")
                    && !usage.get("cache_read_input_tokens").isJsonNull();
            long cacheWrite = hasWrite ? usage.get("cache_creation_input_tokens").getAsLong() : 0;
            long cacheRead = hasRead ? usage.get("cache_read_input_tokens").getAsLong() : 0;
            pendingUsageInput = in + cacheWrite + cacheRead;
            if (hasWrite || hasRead) {
                pendingUsageCacheHit = cacheRead;
                pendingUsageCacheMiss = in + cacheWrite;
            }
            seen = true;
        }
        if (usage.has("output_tokens") && !usage.get("output_tokens").isJsonNull()) {
            pendingUsageOutput = usage.get("output_tokens").getAsLong();
            seen = true;
        }
        if (seen) {
            usageSeen = true;
        }
    }

    /** 把上游错误对象压成一行：type/code + message（过长截断，避免刷屏聊天框）。 */
    private static String describeError(JsonObject error) {
        String type = error.has("type") && !error.get("type").isJsonNull() ? error.get("type").getAsString()
                : error.has("code") && !error.get("code").isJsonNull() ? error.get("code").getAsString() : null;
        String message = error.has("message") && !error.get("message").isJsonNull()
                ? error.get("message").getAsString() : null;
        String detail;
        if (type != null && message != null) {
            detail = type + " - " + message;
        } else if (message != null) {
            detail = message;
        } else {
            detail = type != null ? type : error.toString();
        }
        return detail.length() > 300 ? detail.substring(0, 300) + "..." : detail;
    }

    /** 记录流中途的上游错误（只保留第一条）。 */
    private void recordStreamError(String detail) {
        if (detail != null && !detail.isEmpty() && streamError == null) {
            streamError = "上游流式响应中断: " + detail;
        }
    }

    /**
     * 思考结束回调是否已触发
     */
    public boolean hasReasoningCompleteFired() {
        return reasoningCompleteFired;
    }

    /**
     * 本次流是否因"思考内容出现重复循环"被主动中断
     * @return true 表示模型反复输出同一段思考内容未出正文（检测到重复），流已被中断
     */
    public boolean isReasoningLoopDetected() {
        return reasoningLoopDetected;
    }
    
    /**
     * 取消流式输出
     * 清理所有资源和回调引用
     */
    public void cancel() {
        isCancelled.set(true);
        
        // 清理回调引用以防止内存泄漏
        try {
            onChunkCallback = null;
            onCompleteCallback = null;
            onErrorCallback = null;
            onReasoningCallback = null;
            onReasoningCompleteCallback = null;
            buffer.setLength(0);  // 清空缓冲
            thoughtContent.setLength(0);  // 清空思考内容
            reasoningStartTime = -1;
            reasoningJustCompleted = false;
            reasoningCompleteFired = false;
            toolCallDetected = false;
            nativeToolAccum.clear();
            responsesTextDeltaSeen.clear();
            nativeToolCalls = List.of();
            streamFinishReason = null;
            streamError = null;

            logger.info("[Stream] 流式输出已取消并清理资源");
        } catch (Exception e) {
            logger.warning("[Stream] 取消流式输出时出错: " + e.getMessage());
        }
    }
    
    /**
     * 检查是否已取消
     * @return 是否已取消
     */
    public boolean isCancelled() {
        return isCancelled.get();
    }
    
    /**
     * 检查是否发生错误
     * @return 是否发生错误
     */
    public boolean hasError() {
        return errorOccurred;
    }

    /**
     * 处理流式响应
     * @param response HTTP响应
     * @return 完整的响应文本
     */
    public String processStream(HttpResponse<InputStream> response) throws IOException {
        nativeToolAccum.clear();
        responsesTextDeltaSeen.clear();
        nativeToolCalls = List.of();
        streamFinishReason = null;
        streamError = null;
        StringBuilder fullText = new StringBuilder();
        StringBuilder nonSseFallback = new StringBuilder();  // 非SSE回退缓冲
        // 上次做思考循环重复检测时的思考内容长度：按 LOOP_CHECK_INTERVAL 节流重查
        int lastLoopCheckLen = 0;

        // 看门狗共享状态：只有真实模型数据（data: 行）才重置计时，
        // SSE 心跳注释行（如 ": keep-alive"）仅保活连接，不视为有效进度，
        // 避免上游真正挂起时（心跳不断但无数据）无限等待
        AtomicLong lastReadTime = new AtomicLong(System.currentTimeMillis());

        // 包装 InputStream 以支持读取超时和取消检查
        InputStream timeoutIn = createTimeoutInputStream(response.body(), lastReadTime);

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(timeoutIn, StandardCharsets.UTF_8))) {

            String line;
            boolean foundDataPrefix = false;  // 是否找到了 data: 前缀
            while ((line = reader.readLine()) != null && !isCancelled.get()) {
                if (errorOccurred) {
                    break;  // 如果已发生错误，停止继续处理
                }

                try {
                    line = line.trim();

                    if (line.isEmpty()) {
                        continue;
                    }

                    // SSE 注释行（如 FancyConsole 的心跳 ": keep-alive"）：跳过，
                    // 既不污染 nonSseFallback，也不计入看门狗进度
                    if (line.startsWith(":")) {
                        continue;
                    }
                    // SSE 的其他字段行（Anthropic 流每个数据块前都带 event: message_start 之类）：
                    // 载荷只认 data: 行。此前 event: 行在首个 data: 之前出现时会落进 nonSseFallback，
                    // 纯工具调用回复（整条流没有正文）收尾时被当成非流式 JSON 解析，一次刷三条 WARN
                    if (line.startsWith("event:") || line.startsWith("id:") || line.startsWith("retry:")) {
                        continue;
                    }

                    if (line.startsWith("data:")) {
                        // 真实模型数据到达 → 重置看门狗计时
                        lastReadTime.set(System.currentTimeMillis());
                        foundDataPrefix = true;
                        String data = line.substring(5).trim();

                        if ("[DONE]".equals(data)) {
                            break;
                        }

                        try {
                            String textChunk = extractTextFromSSE(data);

                            // 检测 reasoning 刚结束 → 触发思考结束回调
                            if (reasoningJustCompleted) {
                                reasoningJustCompleted = false;
                                reasoningCompleteFired = true;
                                long thinkingMs = System.currentTimeMillis() - reasoningStartTime;
                                if (onReasoningCompleteCallback != null && !isCancelled.get()) {
                                    try {
                                        onReasoningCompleteCallback.accept(thinkingMs);
                                    } catch (Exception cbError) {
                                        logger.warning("[Stream] 思考结束回调异常: " + cbError.getMessage());
                                    }
                                }
                            }

                            // 思考循环检测（重复检测）：仅当"尚未出正文 && 思考未结束 && 本 chunk 无正文"时检查。
                            // 模型反复输出同一段 reasoning（内心戏）不出正文时，thoughtContent 尾部会出现
                            // 同一单元连续重复——此时才中断；长但持续推进的思考不会被误判。
                            // （真正的"连接挂起、无任何数据"由下方看门狗 readTimeoutSeconds 兜底，不在此处处理。）
                            if (!reasoningLoopDetected && fullText.length() == 0
                                    && !reasoningCompleteFired
                                    && (textChunk == null || textChunk.isEmpty())) {
                                int thoughtLen = thoughtContent.length();
                                if (thoughtLen - lastLoopCheckLen >= LOOP_CHECK_INTERVAL) {
                                    lastLoopCheckLen = thoughtLen;
                                    String repeatedUnit = ReasoningLoopDetector.detect(thoughtContent.toString());
                                    if (repeatedUnit != null) {
                                        reasoningLoopDetected = true;
                                        logger.warning("[Stream] 检测到思考循环：reasoning 尾部同一片段重复 ("
                                                + repeatedUnit.length() + " 字符 × " + ReasoningLoopDetector.MIN_REPEATS
                                                + "+ 次) 仍未输出正文，已中断本次流");
                                        break;
                                    }
                                }
                            }

                            if (textChunk != null && !textChunk.isEmpty()) {
                                // 流起始（尚无任何正文）时裁掉正文前的空白占位。
                                // 部分模型（如 FancyConsole default → agnes-2.5-flash）正文前会先输出
                                // \n 或 \n\n 等空白 delta，若原样进入 buffer，CLIManager 按行切分后
                                // 会在玩家聊天框产生 "◆ " 空行 + 缩进正文（正文开始后的段落空行不受影响）。
                                if (fullText.length() == 0) {
                                    textChunk = ltrim(textChunk);
                                    if (textChunk.isEmpty()) {
                                        continue; // 前导纯空白 chunk：丢弃，不进入 buffer/fullText
                                    }
                                }
                                fullText.append(textChunk);

                                if (!toolCallDetected) {
                                    int hashIndex = textChunk.indexOf('#');
                                    if (hashIndex >= 0) {
                                        toolCallDetected = true;
                                        // buffer 中可能有上一轮 flush 留下的尾部空白（如 \n\n），
                                        // 在 # 被检测到时一并裁掉，避免正文和工具调用之间出现空行
                                        rtrimBuffer();
                                        if (hashIndex > 0) {
                                            String prefix = rtrim(textChunk.substring(0, hashIndex));
                                            if (!prefix.isEmpty()) {
                                                appendWithNewlineFlush(prefix);
                                            }
                                        }
                                    } else {
                                        appendWithNewlineFlush(textChunk);
                                    }
                                }

                                flushBufferIfReady();
                            }
                        } catch (Exception e) {
                            // 记录解析错误但继续处理
                            logger.warning("[Stream] 解析SSE数据失败: " + e.getMessage() + " | 原始数据: " + data);
                            if (plugin.getConfigManager().isDebug()) {
                                logger.warning("[Stream] 完整错误堆栈:");
                                e.printStackTrace();
                            }
                            // 不调用 onErrorCallback，继续处理下一行
                        }
                    } else if (!foundDataPrefix && fullText.length() == 0) {
                        // 还没找到 data: 前缀时，缓存非空行作为非SSE回退
                        nonSseFallback.append(line);
                    }
                } catch (Exception lineProcessingError) {
                    // 行处理异常，记录但继续
                    logger.warning("[Stream] 处理流式行时出错: " + lineProcessingError.getMessage());
                    if (plugin.getConfigManager().isDebug()) {
                        lineProcessingError.printStackTrace();
                    }
                    continue;
                }
            }

            // 如果 SSE 解析没有产生任何文本，尝试作为非流式 JSON 响应解析
            if (fullText.length() == 0 && nonSseFallback.length() > 0 && !isCancelled.get()) {
                String fallbackJson = nonSseFallback.toString();
                try {
                    String fallbackText = extractTextFromSSE(fallbackJson);
                    if (fallbackText != null && !fallbackText.isEmpty()) {
                        logger.info("[Stream] 从非SSE响应中提取到文本 (长度: " + fallbackText.length() + ")");
                        // 与流式路径一致：非SSE回退同样裁掉正文前导空白
                        fallbackText = ltrim(fallbackText);
                        if (!fallbackText.isEmpty()) {
                            fullText.append(fallbackText);
                            buffer.append(fallbackText);
                        }
                    }
                } catch (Exception e) {
                    logger.warning("[Stream] 非SSE回退解析失败: " + e.getMessage());
                }
            }

            // 上游在流中途报错：半截回复不算完成，交给错误回调提示玩家（可 /cli retry）。
            // 此前这类错误帧被静默丢弃，流随后的 EOF 会被当成正常结束，玩家拿到一条残缺或空白的回复。
            if (streamError != null && !isCancelled.get()) {
                throw new IOException(streamError);
            }
            
            flushRemainingBuffer();

            // 流结束时固化为原生函数调用列表（onComplete 回调前）
            finalizeNativeToolCalls();

            // 流结束时统一触发一次 token 用量回调（最后一次 usage 的累计值）
            if (usageSeen && onUsageTokens != null && !isCancelled.get()) {
                try {
                    onUsageTokens.accept(pendingUsageInput, pendingUsageOutput);
                } catch (Exception usageCallbackError) {
                    logger.warning("[Stream] token 用量回调异常: " + usageCallbackError.getMessage());
                }
                // 上下文缓存命中统计：交给回调写入会话对话日志（不再打服务器控制台）
                if (pendingUsageCacheHit > 0 || pendingUsageCacheMiss > 0) {
                    if (onCacheStats != null) {
                        onCacheStats.accept(pendingUsageCacheHit, pendingUsageCacheMiss);
                    }
                }
            }

            // 完成回调：只在未被取消且未出错时触发
            if (!isCancelled.get() && !errorOccurred && onCompleteCallback != null) {
                try {
                    onCompleteCallback.accept(fullText.toString());
                } catch (Exception callbackError) {
                    errorOccurred = true;
                    logger.warning("[Stream] 完成回调异常: " + callbackError.getMessage());
                    if (onErrorCallback != null) {
                        try {
                            onErrorCallback.accept(callbackError);
                        } catch (Exception errorCallbackError) {
                            logger.warning("[Stream] 错误回调异常: " + errorCallbackError.getMessage());
                        }
                    }
                }
            }
            
        } catch (IOException e) {
            // 取消触发的读取中断（看门狗关闭底层流导致 readLine 抛出）属正常流程，不视为错误：
            // 优雅返回已累积的文本，避免上游调用方把“用户取消”误判为错误/超时并展示错误消息
            if (isCancelled.get()) {
                logger.info("[Stream] 流式读取因取消而终止");
                return fullText.toString();
            }

            errorOccurred = true;
            logger.warning("[Stream] IO异常: " + e.getMessage());
            
            if (onErrorCallback != null) {
                try {
                    onErrorCallback.accept(e);
                } catch (Exception errorCallbackException) {
                    logger.warning("[Stream] 错误回调中发生异常: " + errorCallbackException.getMessage());
                    if (plugin.getConfigManager().isDebug()) {
                        errorCallbackException.printStackTrace();
                    }
                }
            }
            throw e;
        }
        
        return fullText.toString();
    }
    
    /**
     * 处理非流式完成的文本（用于 gpt-oss 等不支持流式的模型）
     * 将完整文本通过回调机制传递给 UI，触发完成回调
     * @param fullText 完整的响应文本
     * @return 原始文本
     */
    public String feedCompletedText(String fullText) {
        if (fullText != null && !fullText.isEmpty() && !isCancelled.get() && onChunkCallback != null) {
            try {
                onChunkCallback.accept(fullText);
            } catch (Exception e) {
                logger.warning("[Stream] 非流式文本回调异常: " + e.getMessage());
            }
        }
        // 触发完成回调
        if (!isCancelled.get() && !errorOccurred && onCompleteCallback != null) {
            try {
                onCompleteCallback.accept(fullText != null ? fullText : "");
            } catch (Exception e) {
                errorOccurred = true;
                logger.warning("[Stream] 完成回调异常: " + e.getMessage());
                if (onErrorCallback != null) {
                    try { onErrorCallback.accept(e); } catch (Exception ignored) {}
                }
            }
        }
        return fullText != null ? fullText : "";
    }

    /**
     * Responses 协议（OpenAI 官方 / CloudFlare）的流事件。只有增量事件出正文、思考与工具参数：
     * 官方为顶层扁平 payload（response.output_text.delta / response.refusal.delta /
     * response.reasoning_summary_text.delta / response.reasoning_text.delta /
     * response.function_call_arguments.delta），CloudFlare 的事件多一层 data 嵌套
     * （response.output_text.delta / response.output_text.done / response.reasoning.delta）。
     *
     * 其余 response.*（response.created / in_progress / output_item.added / content_part.* /
     * reasoning_text.done …）只是生命周期通知，携带的是该部分的完整文本而非增量，一律忽略。
     * 此前它们没有专门分支，会掉进 extractTextFromSSE 末尾给无类型 JSON 准备的通用提取规则
     * （顶层 response / content / text 字段）；对着真实流（DeepSeek Responses 端点）实测：
     * response.created / response.in_progress 的 response 对象被当字符串取值而抛异常刷堆栈，
     * response.reasoning_text.done 把完整思考当正文吐出（连同历史一起污染），
     * response.output_text.done 让正文再重复一遍。
     *
     * @return 正文增量；思考、工具参数与控制事件返回 null
     */
    private String handleResponsesEvent(String type, JsonObject json) {
        // CloudFlare 的事件多一层 data 嵌套，官方为顶层扁平 payload
        boolean nested = json.has("data") && json.get("data").isJsonObject();
        JsonObject payload = nested ? json.getAsJsonObject("data") : json;

        // OpenAI 官方 / CF：流结束事件，usage 在 response 对象内（input_tokens/output_tokens）
        if ("response.completed".equals(type) || "response.incomplete".equals(type)) {
            if (json.has("response") && json.get("response").isJsonObject()) {
                JsonObject resp = json.getAsJsonObject("response");
                if (resp.has("usage") && resp.get("usage").isJsonObject()) {
                    JsonObject usage = resp.getAsJsonObject("usage");
                    long pt = usage.has("input_tokens") ? usage.get("input_tokens").getAsLong()
                            : (usage.has("prompt_tokens") ? usage.get("prompt_tokens").getAsLong() : 0);
                    long ct = usage.has("output_tokens") ? usage.get("output_tokens").getAsLong()
                            : (usage.has("completion_tokens") ? usage.get("completion_tokens").getAsLong() : 0);
                    // OpenAI 自动缓存命中数：usage.input_tokens_details.cached_tokens
                    // （chat/completions 兼容字段为 prompt_tokens_details.cached_tokens）
                    long cached = 0;
                    if (usage.has("input_tokens_details") && usage.get("input_tokens_details").isJsonObject()) {
                        JsonObject details = usage.getAsJsonObject("input_tokens_details");
                        if (details.has("cached_tokens") && !details.get("cached_tokens").isJsonNull()) {
                            cached = details.get("cached_tokens").getAsLong();
                        }
                    } else if (usage.has("prompt_tokens_details") && usage.get("prompt_tokens_details").isJsonObject()) {
                        JsonObject details = usage.getAsJsonObject("prompt_tokens_details");
                        if (details.has("cached_tokens") && !details.get("cached_tokens").isJsonNull()) {
                            cached = details.get("cached_tokens").getAsLong();
                        }
                    }
                    if (cached > 0) {
                        pendingUsageCacheHit = cached;
                        pendingUsageCacheMiss = Math.max(0, pt - cached);
                    }
                    if (pt > 0 || ct > 0) {
                        pendingUsageInput = pt;
                        pendingUsageOutput = ct;
                        usageSeen = true;
                    }
                }
                // 结束原因：completed → stop；incomplete 按 incomplete_details.reason 映射
                // （max_output_tokens → length，content_filter → content_filter，其余原样）
                if ("response.incomplete".equals(type) && resp.has("incomplete_details")
                        && resp.get("incomplete_details").isJsonObject()) {
                    JsonObject details = resp.getAsJsonObject("incomplete_details");
                    String reason = details.has("reason") && !details.get("reason").isJsonNull()
                            ? details.get("reason").getAsString() : "incomplete";
                    recordFinishReason("max_output_tokens".equals(reason) ? "length" : reason);
                } else {
                    recordFinishReason("response.incomplete".equals(type) ? "incomplete" : "stop");
                }
            }
            return null;
        }
        // OpenAI 官方错误事件：顶层 error 事件自带 code/message；response.failed 的错误在 response.error 里
        if ("error".equals(type)) {
            String detail = json.has("message") && !json.get("message").isJsonNull()
                    ? json.get("message").getAsString() : describeError(json);
            recordStreamError(detail);
            return null;
        }
        if ("response.failed".equals(type)) {
            String detail = "";
            if (json.has("response") && json.get("response").isJsonObject()) {
                JsonObject resp = json.getAsJsonObject("response");
                if (resp.has("error") && resp.get("error").isJsonObject()) {
                    detail = describeError(resp.getAsJsonObject("error"));
                }
            }
            recordStreamError("response.failed" + (detail.isEmpty() ? "" : ": " + detail));
            return null;
        }

        // OpenAI 官方 / CF：流结束事件，usage 在 response 对象内（input_tokens/output_tokens）
        if ("response.completed".equals(type) || "response.incomplete".equals(type)) {
            if (json.has("response") && json.get("response").isJsonObject()) {
                JsonObject resp = json.getAsJsonObject("response");
                if (resp.has("usage") && resp.get("usage").isJsonObject()) {
                    JsonObject usage = resp.getAsJsonObject("usage");
                    long pt = usage.has("input_tokens") ? usage.get("input_tokens").getAsLong()
                            : (usage.has("prompt_tokens") ? usage.get("prompt_tokens").getAsLong() : 0);
                    long ct = usage.has("output_tokens") ? usage.get("output_tokens").getAsLong()
                            : (usage.has("completion_tokens") ? usage.get("completion_tokens").getAsLong() : 0);
                    // OpenAI 自动缓存命中数：usage.input_tokens_details.cached_tokens
                    // （chat/completions 兼容字段为 prompt_tokens_details.cached_tokens）
                    long cached = 0;
                    if (usage.has("input_tokens_details") && usage.get("input_tokens_details").isJsonObject()) {
                        JsonObject details = usage.getAsJsonObject("input_tokens_details");
                        if (details.has("cached_tokens") && !details.get("cached_tokens").isJsonNull()) {
                            cached = details.get("cached_tokens").getAsLong();
                        }
                    } else if (usage.has("prompt_tokens_details") && usage.get("prompt_tokens_details").isJsonObject()) {
                        JsonObject details = usage.getAsJsonObject("prompt_tokens_details");
                        if (details.has("cached_tokens") && !details.get("cached_tokens").isJsonNull()) {
                            cached = details.get("cached_tokens").getAsLong();
                        }
                    }
                    if (cached > 0) {
                        pendingUsageCacheHit = cached;
                        pendingUsageCacheMiss = Math.max(0, pt - cached);
                    }
                    if (pt > 0 || ct > 0) {
                        pendingUsageInput = pt;
                        pendingUsageOutput = ct;
                        usageSeen = true;
                    }
                }
                // 结束原因：completed → stop；incomplete 按 incomplete_details.reason 映射
                // （max_output_tokens → length，content_filter → content_filter，其余原样）
                if ("response.incomplete".equals(type) && resp.has("incomplete_details")
                        && resp.get("incomplete_details").isJsonObject()) {
                    JsonObject details = resp.getAsJsonObject("incomplete_details");
                    String reason = details.has("reason") && !details.get("reason").isJsonNull()
                            ? details.get("reason").getAsString() : "incomplete";
                    recordFinishReason("max_output_tokens".equals(reason) ? "length" : reason);
                } else {
                    recordFinishReason("response.incomplete".equals(type) ? "incomplete" : "stop");
                }
            }
            return null;
        }
        // OpenAI 官方错误事件：顶层 error 事件自带 code/message；response.failed 的错误在 response.error 里
        if ("error".equals(type)) {
            String detail = json.has("message") && !json.get("message").isJsonNull()
                    ? json.get("message").getAsString() : describeError(json);
            recordStreamError(detail);
            return null;
        }
        if ("response.failed".equals(type)) {
            String detail = "";
            if (json.has("response") && json.get("response").isJsonObject()) {
                JsonObject resp = json.getAsJsonObject("response");
                if (resp.has("error") && resp.get("error").isJsonObject()) {
                    detail = describeError(resp.getAsJsonObject("error"));
                }
            }
            recordStreamError("response.failed" + (detail.isEmpty() ? "" : ": " + detail));
            return null;
        }
        // 推理增量：官方为 reasoning_summary_text / reasoning_text，CloudFlare 为 reasoning
        if ("response.reasoning_summary_text.delta".equals(type) || "response.reasoning_text.delta".equals(type)
                || "response.reasoning.delta".equals(type)) {
            if (payload.has("delta") && !payload.get("delta").isJsonNull()) {
                String rc = payload.get("delta").getAsString();
                if (!rc.isEmpty()) {
                    if (reasoningStartTime == -1) {
                        reasoningStartTime = System.currentTimeMillis();
                    }
                    thoughtContent.append(rc);
                    if (onReasoningCallback != null) {
                        try { onReasoningCallback.accept(rc); } catch (Exception ignored) {}
                    }
                }
            }
            return null;
        }
        // 正文增量
        if ("response.output_text.delta".equals(type)) {
            if (payload.has("delta") && !payload.get("delta").isJsonNull()) {
                // 首次从 reasoning 切换到 content，标记思考结束
                if (!reasoningCompleteFired && !reasoningJustCompleted && reasoningStartTime != -1 && thoughtContent.length() > 0) {
                    reasoningJustCompleted = true;
                }
                if (!nested) {
                    responsesTextDeltaSeen.add(responsesPartKey(payload));
                }
                return payload.get("delta").getAsString();
            }
            return null;
        }
        // 拒答文案也是给玩家看的正文
        if ("response.refusal.delta".equals(type)) {
            if (payload.has("delta") && !payload.get("delta").isJsonNull()) {
                if (!reasoningCompleteFired && !reasoningJustCompleted && reasoningStartTime != -1 && thoughtContent.length() > 0) {
                    reasoningJustCompleted = true;
                }
                return payload.get("delta").getAsString();
            }
            return null;
        }
        // 一段正文完成：CloudFlare 嵌套形态沿用旧行为（done 里带整段正文）；官方扁平形态的 text 是
        // 这一段正文的完整副本——增量已经给过的直接忽略，只有整段没收到过增量时才兜底使用
        if ("response.output_text.done".equals(type)) {
            if (!payload.has("text") || payload.get("text").isJsonNull()) {
                return null;
            }
            if (nested || !responsesTextDeltaSeen.remove(responsesPartKey(payload))) {
                if (!reasoningCompleteFired && !reasoningJustCompleted && reasoningStartTime != -1 && thoughtContent.length() > 0) {
                    reasoningJustCompleted = true;
                }
                return payload.get("text").getAsString();
            }
            return null;
        }
        // 原生函数调用：CF 为嵌套 data.item，OpenAI 官方为顶层 item。
        // added 登记调用，参数按增量累积；done 事件只在没有增量时兜底补齐
        if ("response.output_item.added".equals(type) || "response.output_item.done".equals(type)) {
            JsonObject item = payload.has("item") && payload.get("item").isJsonObject()
                    ? payload.getAsJsonObject("item") : null;
            if (item != null && item.has("type") && !item.get("type").isJsonNull()
                    && "function_call".equals(item.get("type").getAsString())) {
                mergeResponsesFunctionCall(payload, item);
            }
            return null;
        }
        if ("response.function_call_arguments.delta".equals(type)) {
            if (payload.has("delta") && !payload.get("delta").isJsonNull()) {
                String frag = payload.get("delta").getAsString();
                // 按 output_index 归并到对应 call（通常只有一个并行 call），key 与 added 分支一致
                String key = "idx_" + responsesOutputIndex(payload, 0);
                if (nativeToolAccum.containsKey(key)) {
                    nativeToolAccum.get(key).arguments().append(frag);
                } else {
                    nativeToolAccum.put(key, new ToolCallAccum(responsesOutputIndex(payload, 0), null, null, new StringBuilder(frag)));
                }
            }
            return null;
        }
        if ("response.function_call_arguments.done".equals(type)) {
            if (payload.has("arguments") && !payload.get("arguments").isJsonNull()) {
                int outIdx = responsesOutputIndex(payload, 0);
                ToolCallAccum existing = nativeToolAccum.get("idx_" + outIdx);
                if (existing == null || existing.arguments().length() == 0) {
                    String args = payload.get("arguments").getAsString();
                    nativeToolAccum.put("idx_" + outIdx, existing == null
                            ? new ToolCallAccum(outIdx, null, null, new StringBuilder(args))
                            : new ToolCallAccum(outIdx, existing.id(), existing.name(), new StringBuilder(args)));
                }
            }
            return null;
        }
        // 其余生命周期事件（response.created / in_progress / output_item.added / content_part.* /
        // reasoning_text.done 等）：忽略
        return null;
    }

    /** 官方 Responses 事件按 (output_index, content_index) 定位一段正文；字段缺失时都按 0。 */
    private static String responsesPartKey(JsonObject payload) {
        int part = payload.has("content_index") && !payload.get("content_index").isJsonNull()
                ? payload.get("content_index").getAsInt() : 0;
        return responsesOutputIndex(payload, 0) + ":" + part;
    }

    /** 事件所属输出项的序号；字段缺失时取 fallback。 */
    private static int responsesOutputIndex(JsonObject payload, int fallback) {
        return payload.has("output_index") && !payload.get("output_index").isJsonNull()
                ? payload.get("output_index").getAsInt() : fallback;
    }

    /** 登记或补齐一个 function_call 输出项（added 与 done 事件共用）：按 output_index 归并。 */
    private void mergeResponsesFunctionCall(JsonObject payload, JsonObject item) {
        String name = item.has("name") && !item.get("name").isJsonNull() ? item.get("name").getAsString() : null;
        String callId = item.has("call_id") && !item.get("call_id").isJsonNull() ? item.get("call_id").getAsString() : null;
        String args = item.has("arguments") && !item.get("arguments").isJsonNull() ? item.get("arguments").getAsString() : "";
        // 缺 output_index 时退回当前容量，保证与 args delta 分支 key 一致
        int outIdx = responsesOutputIndex(payload, nativeToolAccum.size());
        String key = "idx_" + outIdx;
        ToolCallAccum existing = nativeToolAccum.get(key);
        if (existing == null) {
            nativeToolAccum.put(key, new ToolCallAccum(outIdx, callId, name, new StringBuilder(args)));
            return;
        }
        // 同一 output_index 再次出现（重复 added，或 done 在增量之后）：只补缺失的字段与参数
        nativeToolAccum.put(key, new ToolCallAccum(outIdx,
                existing.id() != null ? existing.id() : callId,
                existing.name() != null ? existing.name() : name,
                existing.arguments().length() == 0 && !args.isEmpty() ? new StringBuilder(args) : existing.arguments()));
    }

    /**
     * 从SSE数据行中提取文本内容
     * 支持多种格式：
     * 1. CloudFlare原生格式: {"response":"text"}
     * 2. OpenAI格式: {"choices":[{"delta":{"content":"text"}}]}
     * 3. CloudFlare Responses API: {"type":"response.output_text.delta","data":{"delta":"text"}}
     * 4. 通用格式: {"content":"text"} 或 {"text":"text"}
     *
     * @param jsonStr JSON字符串
     * @return 提取的文本内容，如果无法解析返回null
     * @throws IllegalArgumentException 如果JSON格式完全无效
     */
    private String extractTextFromSSE(String jsonStr) throws IllegalArgumentException {
        if (jsonStr == null || jsonStr.isEmpty()) {
            return null;
        }

        try {
            JsonObject json = gson.fromJson(jsonStr, JsonObject.class);

            if (json == null) {
                logger.warning("[Stream] JSON解析结果为null: " + jsonStr);
                return null;
            }

            // 标记本 chunk 是否包含 reasoning（思考）内容或纯控制信息
            // （finish_reason / usage / tool_calls），若是则无需在末尾打印"无法提取"的调试日志
            boolean hasReasoningInChunk = false;
            boolean hasControlData = false;

            // 流中途的错误帧（通用 {"error":{...}} 形态：Anthropic 的 error 事件及其无名错误帧、
            // 部分网关在 200 之后补发的错误帧）。记下来由 processStream 在流结束时抛出。
            if (json.has("error") && json.get("error").isJsonObject()) {
                recordStreamError(describeError(json.getAsJsonObject("error")));
                return null;
            }

            // 检测 SSE usage 字段（API 返回的真实 token 消耗）。
            // 某些模型会在每个 chunk 都附带 usage（累计值），只暂存最后一次，流结束时统一触发一次
            if (json.has("usage") && json.get("usage").isJsonObject()) {
                hasControlData = true; // 纯 usage 统计 chunk，由上方代码消费，不是"无法提取"的异常
                JsonObject usage = json.getAsJsonObject("usage");
                long pt = usage.has("prompt_tokens") ? usage.get("prompt_tokens").getAsLong() : 0;
                long ct = usage.has("completion_tokens") ? usage.get("completion_tokens").getAsLong() : 0;
                if (pt > 0 || ct > 0) {
                    pendingUsageInput = pt;
                    pendingUsageOutput = ct;
                    // 上下文缓存命中统计（DeepSeek 等返回 prompt_cache_hit_tokens / prompt_cache_miss_tokens）
                    if (usage.has("prompt_cache_hit_tokens")) {
                        pendingUsageCacheHit = usage.get("prompt_cache_hit_tokens").getAsLong();
                    }
                    if (usage.has("prompt_cache_miss_tokens")) {
                        pendingUsageCacheMiss = usage.get("prompt_cache_miss_tokens").getAsLong();
                    }
                    usageSeen = true;
                }
            }

            // 1. 尝试解析 OpenAI 格式 (choices 数组)
            if (json.has("choices") && json.get("choices").isJsonArray()) {
                var choices = json.getAsJsonArray("choices");
                if (choices.size() > 0) {
                    var choice = choices.get(0).getAsJsonObject();
                    // 流结束标记（finish_reason）chunk：无文本，不打印"无法提取"
                    if (choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()) {
                        hasControlData = true;
                        recordFinishReason(choice.get("finish_reason").getAsString());
                    }
                    if (choice.has("delta") && choice.get("delta").isJsonObject()) {
                        var delta = choice.getAsJsonObject("delta");
                        // 原生函数调用：tool_calls 与 content 可能同框出现，必须在 return 前处理
                        handleDeltaToolCalls(delta);
                        // 纯 tool_calls 增量由 handleDeltaToolCalls 消费，不是"无法提取"的异常
                        if (delta.has("tool_calls") && !delta.get("tool_calls").isJsonNull()) {
                            hasControlData = true;
                        }
                        if (delta.has("content") && !delta.get("content").isJsonNull()) {
                            // 首次从 reasoning 切换到 content，标记思考结束
                            if (!reasoningCompleteFired && !reasoningJustCompleted && reasoningStartTime != -1 && thoughtContent.length() > 0) {
                                reasoningJustCompleted = true;
                            }
                            return delta.get("content").getAsString();
                        }
                        // 捕获思考模型的 reasoning_content（DeepSeek R1, OpenAI o1/o3 等）
                        boolean capturedReasoning = false;
                        if (delta.has("reasoning_content") && !delta.get("reasoning_content").isJsonNull()) {
                            String rc = delta.get("reasoning_content").getAsString();
                            if (!rc.isEmpty()) {
                                hasReasoningInChunk = true;
                                capturedReasoning = true;
                                // 第一个非空 reasoning token → 开始计时
                                if (reasoningStartTime == -1) {
                                    reasoningStartTime = System.currentTimeMillis();
                                }
                                thoughtContent.append(rc);
                                if (onReasoningCallback != null) {
                                    try { onReasoningCallback.accept(rc); } catch (Exception ignored) {}
                                }
                            }
                        }
                        // 捕获 Gemma 等模型的 reasoning 字段（CloudFlare Workers AI 兼容格式）
                        // 仅当 reasoning_content 未命中时使用，避免同一 chunk 双字段重复累积
                        if (!capturedReasoning && delta.has("reasoning") && !delta.get("reasoning").isJsonNull()) {
                            String rc = delta.get("reasoning").getAsString();
                            if (!rc.isEmpty()) {
                                hasReasoningInChunk = true;
                                if (reasoningStartTime == -1) {
                                    reasoningStartTime = System.currentTimeMillis();
                                }
                                thoughtContent.append(rc);
                                if (onReasoningCallback != null) {
                                    try { onReasoningCallback.accept(rc); } catch (Exception ignored) {}
                                }
                            }
                        }
                    }
                    if (choice.has("text") && !choice.get("text").isJsonNull()) {
                        return choice.get("text").getAsString();
                    }
                }
            }

            // 2. Responses 协议（OpenAI 官方 / CloudFlare）的流事件：统一走专门处理，
            //    不掉进末尾给无类型 JSON 准备的通用提取规则（原因见 handleResponsesEvent 注释）
            if (json.has("type") && !json.get("type").isJsonNull()) {
                String type = json.get("type").getAsString();
                if (type.startsWith("response.") || "error".equals(type)) {
                    // 只有增量事件出正文；其余 response.* 都是生命周期/控制事件
                    hasControlData = true;
                    return handleResponsesEvent(type, json);
                }
                // 3. Anthropic Messages SSE 事件（与 response.* 无前缀冲突）
                //   message_start / content_block_start / content_block_delta / content_block_stop
                //   / message_delta / message_stop / ping
                if ("content_block_delta".equals(type)) {
                    if (json.has("delta") && json.get("delta").isJsonObject()) {
                        JsonObject delta = json.getAsJsonObject("delta");
                        String deltaType = delta.has("type") && !delta.get("type").isJsonNull()
                                ? delta.get("type").getAsString() : "";
                        if ("text_delta".equals(deltaType) && delta.has("text") && !delta.get("text").isJsonNull()) {
                            // 首次从 thinking 切换到正文，标记思考结束
                            if (!reasoningCompleteFired && !reasoningJustCompleted && reasoningStartTime != -1 && thoughtContent.length() > 0) {
                                reasoningJustCompleted = true;
                            }
                            return delta.get("text").getAsString();
                        }
                        if ("thinking_delta".equals(deltaType) && delta.has("thinking") && !delta.get("thinking").isJsonNull()) {
                            String rc = delta.get("thinking").getAsString();
                            if (!rc.isEmpty()) {
                                hasReasoningInChunk = true;
                                if (reasoningStartTime == -1) {
                                    reasoningStartTime = System.currentTimeMillis();
                                }
                                thoughtContent.append(rc);
                                if (onReasoningCallback != null) {
                                    try { onReasoningCallback.accept(rc); } catch (Exception ignored) {}
                                }
                            }
                            return null;
                        }
                        if ("input_json_delta".equals(deltaType) && delta.has("partial_json") && !delta.get("partial_json").isJsonNull()) {
                            hasControlData = true;
                            String frag = delta.get("partial_json").getAsString();
                            // 按 content_block_index 归并到对应 tool_use，key 与 content_block_start 分支一致
                            int blockIdx = json.has("index") && !json.get("index").isJsonNull()
                                    ? json.get("index").getAsInt() : 0;
                            String key = "idx_" + blockIdx;
                            if (nativeToolAccum.containsKey(key)) {
                                nativeToolAccum.get(key).arguments().append(frag);
                            } else {
                                nativeToolAccum.put(key, new ToolCallAccum(blockIdx, null, null, new StringBuilder(frag)));
                            }
                            return null;
                        }
                    }
                    return null;
                }
                if ("content_block_start".equals(type)) {
                    hasControlData = true;
                    if (json.has("content_block") && json.get("content_block").isJsonObject()) {
                        JsonObject block = json.getAsJsonObject("content_block");
                        if (block.has("type") && "tool_use".equals(block.get("type").getAsString())) {
                            String name = block.has("name") && !block.get("name").isJsonNull() ? block.get("name").getAsString() : null;
                            String callId = block.has("id") && !block.get("id").isJsonNull() ? block.get("id").getAsString() : null;
                            int blockIdx = json.has("index") && !json.get("index").isJsonNull()
                                    ? json.get("index").getAsInt() : nativeToolAccum.size();
                            String key = "idx_" + blockIdx;
                            ToolCallAccum existing = nativeToolAccum.get(key);
                            if (existing == null) {
                                nativeToolAccum.put(key, new ToolCallAccum(blockIdx, callId, name, new StringBuilder()));
                            } else if (existing.name() == null && name != null) {
                                // 先收到 input_json_delta 后补 start：补齐 id/name，保留已累积参数
                                nativeToolAccum.put(key, new ToolCallAccum(blockIdx, callId, name, existing.arguments()));
                            }
                        }
                    }
                    return null;
                }
                if ("message_start".equals(type)) {
                    hasControlData = true;
                    if (json.has("message") && json.get("message").isJsonObject()) {
                        JsonObject message = json.getAsJsonObject("message");
                        if (message.has("usage") && message.get("usage").isJsonObject()) {
                            applyAnthropicUsage(message.getAsJsonObject("usage"));
                        }
                    }
                    return null;
                }
                if ("message_delta".equals(type)) {
                    hasControlData = true;
                    if (json.has("delta") && json.get("delta").isJsonObject()) {
                        JsonObject delta = json.getAsJsonObject("delta");
                        if (delta.has("stop_reason") && !delta.get("stop_reason").isJsonNull()) {
                            // Anthropic 的 stop_reason 统一成 OpenAI 叫法（end_turn → stop 等），上层只认后者
                            recordFinishReason(ResponseParser.normalizeAnthropicStopReason(
                                    delta.get("stop_reason").getAsString()));
                        }
                    }
                    // 最终用量以最后一条 message_delta 为准（DeepSeek 兼容端点实测：最终输入量与
                    // 缓存命中数都在这里，message_start 里只是初始值），字段出现即覆盖
                    if (json.has("usage") && json.get("usage").isJsonObject()) {
                        applyAnthropicUsage(json.getAsJsonObject("usage"));
                    }
                    return null;
                }
                if ("message_stop".equals(type) || "content_block_stop".equals(type) || "ping".equals(type)) {
                    hasControlData = true;
                    return null;
                }
            }

            // 3. 尝试解析 CloudFlare Responses API 非流式格式
            // {"output":[{"type":"message","content":[{"type":"output_text","text":"..."}]}]}
            if (json.has("output") && json.get("output").isJsonArray()) {
                JsonArray output = json.getAsJsonArray("output");
                for (int i = 0; i < output.size(); i++) {
                    JsonObject item = output.get(i).getAsJsonObject();
                    String itemType = item.has("type") ? item.get("type").getAsString() : "";
                    // 提取 reasoning 内容
                    if ("reasoning".equals(itemType) && !hasReasoningInChunk) {
                        hasReasoningInChunk = true;
                        StringBuilder rcBuilder = new StringBuilder();
                        // 尝试从 summary 字段解析（可能是数组或字符串）
                        if (item.has("summary")) {
                            JsonElement summaryEl = item.get("summary");
                            if (summaryEl.isJsonArray()) {
                                JsonArray summaries = summaryEl.getAsJsonArray();
                                for (int j = 0; j < summaries.size(); j++) {
                                    JsonObject s = summaries.get(j).getAsJsonObject();
                                    if (s.has("text") && !s.get("text").isJsonNull()) {
                                        String text = s.get("text").getAsString();
                                        if (!text.isEmpty()) {
                                            if (rcBuilder.length() > 0) rcBuilder.append("\n");
                                            rcBuilder.append(text);
                                        }
                                    }
                                }
                            } else if (summaryEl.isJsonPrimitive()) {
                                String text = summaryEl.getAsString();
                                if (!text.isEmpty()) {
                                    rcBuilder.append(text);
                                }
                            }
                        }
                        // 如果 summary 没有内容，尝试从 content 数组解析
                        if (rcBuilder.length() == 0 && item.has("content") && item.get("content").isJsonArray()) {
                            JsonArray reasoningContents = item.getAsJsonArray("content");
                            for (int j = 0; j < reasoningContents.size(); j++) {
                                JsonObject c = reasoningContents.get(j).getAsJsonObject();
                                String ct = c.has("type") ? c.get("type").getAsString() : "";
                                if (("reasoning_text".equals(ct) || "text".equals(ct)) && c.has("text") && !c.get("text").isJsonNull()) {
                                    String text = c.get("text").getAsString();
                                    if (!text.isEmpty()) {
                                        if (rcBuilder.length() > 0) rcBuilder.append("\n");
                                        rcBuilder.append(text);
                                    }
                                }
                            }
                        }
                        if (rcBuilder.length() > 0) {
                            if (reasoningStartTime == -1) {
                                reasoningStartTime = System.currentTimeMillis();
                            }
                            thoughtContent.append(rcBuilder);
                            if (onReasoningCallback != null) {
                                try { onReasoningCallback.accept(rcBuilder.toString()); } catch (Exception ignored) {}
                            }
                        }
                    }
                    // 提取消息内容
                    if ("message".equals(itemType) && item.has("content") && item.get("content").isJsonArray()) {
                        JsonArray contents = item.getAsJsonArray("content");
                        for (int j = 0; j < contents.size(); j++) {
                            JsonObject contentObj = contents.get(j).getAsJsonObject();
                            String contentType = contentObj.has("type") ? contentObj.get("type").getAsString() : "";
                            if ("output_text".equals(contentType) && !contentObj.get("text").isJsonNull()) {
                                String text = contentObj.get("text").getAsString();
                                if (text != null && !text.isEmpty()) {
                                    // 首次从 reasoning 切换到 content，标记思考结束
                                    if (!reasoningCompleteFired && !reasoningJustCompleted && reasoningStartTime != -1 && thoughtContent.length() > 0) {
                                        reasoningJustCompleted = true;
                                    }
                                    return text;
                                }
                            }
                        }
                    }
                }
            }

            // 4. 尝试解析 CloudFlare 原生 response 格式
            if (json.has("response") && !json.get("response").isJsonNull()) {
                return json.get("response").getAsString();
            }

            // 5. 尝试解析通用 content 格式
            if (json.has("content") && !json.get("content").isJsonNull()) {
                return json.get("content").getAsString();
            }

            // 6. 尝试解析通用 text 格式
            if (json.has("text") && !json.get("text").isJsonNull()) {
                return json.get("text").getAsString();
            }

            // 如果到这里，可能是其他格式的 SSE 数据（如 [DONE] 标记或控制信息）
            // reasoning 内容/控制信息已在前面捕获，跳过日志避免噪音
            if (plugin.getConfigManager().isDebug() && !hasReasoningInChunk && !hasControlData) {
                logger.info("[Stream] 无法从JSON中提取文本内容: " + jsonStr);
            }

        } catch (com.google.gson.JsonSyntaxException jsonSyntaxError) {
            // JSON 格式错误
            logger.warning("[Stream] JSON语法错误: " + jsonSyntaxError.getMessage());
            if (plugin.getConfigManager().isDebug()) {
                logger.warning("[Stream] 原始数据: " + jsonStr);
            }
            throw new IllegalArgumentException("JSON格式无效: " + jsonSyntaxError.getMessage(), jsonSyntaxError);
        } catch (Exception e) {
            logger.warning("[Stream] 提取文本异常: " + e.getClass().getName() + " - " + e.getMessage());
            if (plugin.getConfigManager().isDebug()) {
                logger.warning("[Stream] 原始数据: " + jsonStr);
                e.printStackTrace();
            }
            // 不重新抛出，继续处理
        }

        return null;
    }

    /**
     * 解析 OpenAI 流式 delta 中的 tool_calls 数组，按 id 归并累加。
     * CF gemma 并行调用共享同一 index 且参数分片不带 id，因此不能按 index 归并。
     * 规则：带 id 的 delta 按 id 归并并设为当前活跃调用；无 id 的参数分片
     * 顺序路由到当前活跃调用（CF 按序生成调用，一个流完才流下一个）。
     * 无 id 且带 name 的 delta（测试/非标准流）退化为按 index 归并。
     */
    private void handleDeltaToolCalls(JsonObject delta) {
        if (!delta.has("tool_calls") || !delta.get("tool_calls").isJsonArray()) {
            return;
        }
        JsonArray toolCalls = delta.getAsJsonArray("tool_calls");
        for (int i = 0; i < toolCalls.size(); i++) {
            JsonElement el = toolCalls.get(i);
            if (!el.isJsonObject()) continue;
            JsonObject tc = el.getAsJsonObject();
            String id = tc.has("id") && !tc.get("id").isJsonNull() ? tc.get("id").getAsString() : null;
            int index = tc.has("index") ? tc.get("index").getAsInt() : 0;
            String name = null;
            String arguments = null;
            if (tc.has("function") && tc.get("function").isJsonObject()) {
                JsonObject fn = tc.getAsJsonObject("function");
                if (fn.has("name") && !fn.get("name").isJsonNull()) {
                    name = fn.get("name").getAsString();
                }
                if (fn.has("arguments") && !fn.get("arguments").isJsonNull()) {
                    arguments = fn.get("arguments").getAsString();
                }
            }

            if (id != null) {
                // 标准流：按 id 归并，并设为当前活跃调用（CF 后续无 id 分片路由到这里）
                ToolCallAccum acc = nativeToolAccum.computeIfAbsent(id,
                        k -> new ToolCallAccum(index, id, null, new StringBuilder()));
                if (name != null && acc.name() == null) {
                    acc = new ToolCallAccum(index, id, name, acc.arguments());
                    nativeToolAccum.put(id, acc);
                }
                if (arguments != null) {
                    acc.arguments().append(arguments);
                }
                currentToolCallKey = id;
            } else if (name != null) {
                // 无 id 但带 name：退化为按 index 归并（测试/非标准流）
                String key = "sse_" + index;
                ToolCallAccum acc = nativeToolAccum.computeIfAbsent(key,
                        k -> new ToolCallAccum(index, null, null, new StringBuilder()));
                if (acc.name() == null) {
                    acc = new ToolCallAccum(index, null, name, acc.arguments());
                    nativeToolAccum.put(key, acc);
                }
                if (arguments != null) {
                    acc.arguments().append(arguments);
                }
                currentToolCallKey = key;
            } else if (arguments != null) {
                // 无 id 无 name：CF 参数分片，顺序路由到当前活跃调用
                if (currentToolCallKey != null && nativeToolAccum.containsKey(currentToolCallKey)) {
                    nativeToolAccum.get(currentToolCallKey).arguments().append(arguments);
                } else {
                    String key = "sse_" + index;
                    ToolCallAccum acc = nativeToolAccum.computeIfAbsent(key,
                            k -> new ToolCallAccum(index, null, null, new StringBuilder()));
                    acc.arguments().append(arguments);
                    currentToolCallKey = key;
                }
            }
        }
    }

    /**
     * 流结束时把累加器固化为 NativeToolCall 列表。
     * arguments 片段若解析失败（无效 JSON）保留原始片段，字符串型工具能容忍。
     */
    private void finalizeNativeToolCalls() {
        List<NativeToolCall> calls = new ArrayList<>();
        for (ToolCallAccum acc : nativeToolAccum.values()) {
            if (acc.name() == null || acc.name().isEmpty()) {
                continue;
            }
            calls.add(new NativeToolCall(acc.id(), acc.name(), acc.arguments().toString()));
        }
        nativeToolCalls = List.copyOf(calls);
    }

    /**
     * 计算文本在Minecraft聊天框中的视觉宽度
     * 中文字符/全角字符权重为 1.7，ASCII/半角字符权重为 1.1
     * 计数前剥离 ** 加粗标记
     * @param text 要计算的文本
     * @return 视觉宽度值
     */
    private double getVisualWidth(CharSequence text) {
        // 剥离 ** 加粗标记，不计入视觉宽度
        String cleaned = text.toString().replace("**", "");
        double width = 0;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (isFullWidth(c)) {
                width += 1.7;
            } else {
                width += 1.1;
            }
        }
        return width;
    }

    private boolean isFullWidth(char c) {
        // CJK Radicals Supplement
        if (c >= 0x2E80 && c <= 0x2EFF) return true;
        // Kangxi Radicals
        if (c >= 0x2F00 && c <= 0x2FDF) return true;
        // Ideographic Description Characters
        if (c >= 0x2FF0 && c <= 0x2FFF) return true;
        // CJK Symbols and Punctuation（全角空格、各种中文标点）
        if (c >= 0x3000 && c <= 0x303F) return true;
        // Hiragana
        if (c >= 0x3040 && c <= 0x309F) return true;
        // Katakana
        if (c >= 0x30A0 && c <= 0x30FF) return true;
        // Bopomofo
        if (c >= 0x3100 && c <= 0x312F) return true;
        // Hangul Compatibility Jamo
        if (c >= 0x3130 && c <= 0x318F) return true;
        // Enclosed CJK Letters and Months
        if (c >= 0x3200 && c <= 0x33FF) return true;
        // CJK Unified Ideographs Extension A
        if (c >= 0x3400 && c <= 0x4DBF) return true;
        // Yijing Hexagram Symbols
        if (c >= 0x4DC0 && c <= 0x4DFF) return true;
        // CJK Unified Ideographs
        if (c >= 0x4E00 && c <= 0x9FFF) return true;
        // Yi Script
        if (c >= 0xA000 && c <= 0xA4CF) return true;
        // Hangul Syllables
        if (c >= 0xAC00 && c <= 0xD7AF) return true;
        // CJK Compatibility Ideographs
        if (c >= 0xF900 && c <= 0xFAFF) return true;
        // Vertical Forms
        if (c >= 0xFE10 && c <= 0xFE1F) return true;
        // CJK Compatibility Forms
        if (c >= 0xFE30 && c <= 0xFE4F) return true;
        // Fullwidth Forms: fullwidth ASCII variants, fullwidth left/right white parenthesis, fullwidth signs
        if (c >= 0xFF01 && c <= 0xFF60) return true;
        if (c >= 0xFFE0 && c <= 0xFFE6) return true;
        return false;
    }

    /**
     * 如果缓冲区的视觉宽度达到阈值，则发送并清空
     */
    private void flushBufferIfReady() {
        if (getVisualWidth(buffer) >= MAX_LINE_WIDTH) {
            flushBuffer();
        }
    }

    /**
     * 强制发送缓冲区内容（忽略视觉宽度阈值）
     */
    private void flushBuffer() {
        if (buffer.length() == 0) return;
        String text = buffer.toString();
        if (!toolCallDetected) {
            int hashIndex = text.indexOf('#');
            if (hashIndex >= 0) {
                toolCallDetected = true;
                text = text.substring(0, hashIndex);
            }
        }
        buffer.setLength(0);
        if (onChunkCallback != null && !text.isEmpty()) {
            try {
                onChunkCallback.accept(text);
            } catch (Exception callbackError) {
                errorOccurred = true;
                logger.warning("[Stream] Flush回调异常: " + callbackError.getMessage());
                if (onErrorCallback != null) {
                    try { onErrorCallback.accept(callbackError); } catch (Exception e) {}
                }
            }
        }
    }

    /**
     * 发送剩余的缓冲区内容（最终 flush，裁掉尾部空白）
     */
    private void flushRemainingBuffer() {
        if (buffer.length() > 0 && !isCancelled.get()) {
            rtrimBuffer();
            flushBuffer();
        }
    }

    /**
     * 追加文本到缓冲区，遇 \\n 自动分段 flush。
     * 最后一个 \\n 及之后的内容留在缓冲区，不立即 flush：
     * - 若下个 chunk 是普通文本 → \\n 变为正常的行分隔
     * - 若下个 chunk 是 # → rtrimBuffer 裁掉，避免工具调用前出现空行
     */
    private void appendWithNewlineFlush(String text) {
        if (text.isEmpty()) return;
        // 纯空白 chunk（如 \\n\\n）全部留在 buffer，等下一个 chunk 决定命运
        if (text.trim().isEmpty()) {
            buffer.append(text);
            return;
        }
        int lastNewline = text.lastIndexOf('\n');
        if (lastNewline >= 0) {
            // 最后一个 \\n 之前的内容立即 flush
            if (lastNewline > 0) {
                buffer.append(text.substring(0, lastNewline));
                flushBuffer();
            }
            // 最后一个 \\n 及之后的内容留在 buffer
            buffer.append(text.substring(lastNewline));
        } else {
            buffer.append(text);
        }
    }

    /**
     * 去掉字符串尾部空白字符（空格、\\r、\\n、\\t 等）
     */
    private static String rtrim(String text) {
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * 去掉字符串前导空白字符（空格、\r、\n、\t 等）
     */
    private static String ltrim(String text) {
        int start = 0;
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) {
            start++;
        }
        return text.substring(start);
    }

    /**
     * 就地裁掉 buffer 尾部的空白字符，避免 # 工具调用前残留空行
     */
    private void rtrimBuffer() {
        int end = buffer.length();
        while (end > 0 && Character.isWhitespace(buffer.charAt(end - 1))) {
            end--;
        }
        if (end < buffer.length()) {
            buffer.setLength(end);
        }
    }

    /**
     * 创建支持读取超时的 InputStream 包装器
     *
     * 注意：不再依赖 InputStream.available() 轮询判断“是否有数据”。
     * java.net.http.HttpClient 的响应流在 HTTP/1.1 chunked 传输下 available()
     * 可能持续返回 0（即使数据已到达内部缓冲），导致“数据明明在传却被误判为无数据”而提前超时。
     *
     * 改为“阻塞读 + 看门狗”方案：
     *  - read() 直接阻塞在底层流上，数据到达即返回；
     *  - 看门狗线程监控距最后一次“真实数据”读取的时间（由调用方在 data: 行时更新 lastReadTime），
     *    超过 readTimeoutSeconds 仍无真实数据时主动关闭底层流解除阻塞，并抛出明确的超时异常；
     *    心跳注释行不算有效进度，保证上游真挂起时仍能超时。
     *
     * @param in 原始输入流
     * @param lastReadTime 共享的最后一次真实数据读取时间戳（由行处理循环更新）
     * @return 带超时控制的输入流
     */
    private InputStream createTimeoutInputStream(InputStream in, AtomicLong lastReadTime) {
        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicBoolean closed = new AtomicBoolean(false);

        Thread watchdog = new Thread(() -> {
            while (!closed.get()) {
                if (isCancelled.get()) {
                    // 取消时关闭流以解除阻塞中的 read()
                    try { in.close(); } catch (IOException ignored) {}
                    return;
                }
                long idle = System.currentTimeMillis() - lastReadTime.get();
                if (idle >= readTimeoutSeconds * 1000L) {
                    timedOut.set(true);
                    try { in.close(); } catch (IOException ignored) {}
                    return;
                }
                try {
                    Thread.sleep(READ_POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "FancyHelper-StreamWatchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        return new InputStream() {

            @Override
            public int read() throws IOException {
                int b;
                try {
                    b = in.read();
                } catch (IOException e) {
                    throw translateReadError(e, timedOut);
                }
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n;
                try {
                    n = in.read(b, off, len);
                } catch (IOException e) {
                    throw translateReadError(e, timedOut);
                }
                return n;
            }

            @Override
            public int available() throws IOException {
                return in.available();
            }

            @Override
            public void close() throws IOException {
                closed.set(true);
                in.close();
            }
        };
    }

    /**
     * 将底层流读取异常转换为明确的超时/取消提示
     */
    private IOException translateReadError(IOException e, AtomicBoolean timedOut) {
        if (timedOut.get()) {
            return new IOException("流式读取超时 (" + readTimeoutSeconds + " 秒无数据)");
        }
        if (isCancelled.get()) {
            return new IOException("流式读取已取消");
        }
        return e;
    }
}
