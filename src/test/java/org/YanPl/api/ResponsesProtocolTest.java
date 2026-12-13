package org.YanPl.api;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.YanPl.FancyHelper;
import org.YanPl.manager.ConfigManager;
import org.YanPl.model.AIResponse;
import org.YanPl.model.NativeToolCall;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@DisplayName("OpenAI Responses 协议测试")
class ResponsesProtocolTest {

    private ResponseParser parser;
    private LLMClient client;
    private Gson gson;
    private ConfigManager configManager;
    private StreamingHandler handler;

    @BeforeEach
    void setUp() {
        parser = new ResponseParser();
        gson = new Gson();
        FancyHelper plugin = Mockito.mock(FancyHelper.class);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("TestLogger"));
        configManager = Mockito.mock(ConfigManager.class);
        when(plugin.getConfigManager()).thenReturn(configManager);
        when(configManager.getApiTimeoutSeconds()).thenReturn(120);
        when(configManager.getFancyTemperature()).thenReturn(null);
        client = new LLMClient(plugin);
    }

    private JsonObject parse(String json) {
        return gson.fromJson(json, JsonObject.class);
    }

    private String invokeUrlBuilder(String apiUrl) throws Exception {
        Method m = LLMClient.class.getDeclaredMethod("buildResponsesApiUrl", String.class);
        m.setAccessible(true);
        return (String) m.invoke(client, apiUrl);
    }

    private JsonObject invokeBodyBuilder(JsonArray messages, String model, boolean stream) throws Exception {
        Method m = LLMClient.class.getDeclaredMethod("buildResponsesBody", JsonArray.class, String.class, boolean.class);
        m.setAccessible(true);
        return (JsonObject) m.invoke(client, messages, model, stream);
    }

    private JsonArray openAiStyleMessages() {
        JsonArray messages = new JsonArray();
        JsonObject system = new JsonObject();
        system.addProperty("role", "system");
        system.addProperty("content", "系统提示词A");
        messages.add(system);
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "你好");
        messages.add(user);
        return messages;
    }

    // ======================== 端点补全 ========================

    @Test
    @DisplayName("裸域名自动补全 /v1/responses")
    void testUrlBareHost() throws Exception {
        assertEquals("https://api.openai.com/v1/responses", invokeUrlBuilder("https://api.openai.com"));
    }

    @Test
    @DisplayName("带 /v1 的地址补全 /responses")
    void testUrlWithV1() throws Exception {
        assertEquals("https://gateway.example.com/v1/responses", invokeUrlBuilder("https://gateway.example.com/v1"));
    }

    @Test
    @DisplayName("完整端点保持原样")
    void testUrlFullEndpoint() throws Exception {
        assertEquals("https://api.openai.com/v1/responses", invokeUrlBuilder("https://api.openai.com/v1/responses"));
    }

    @Test
    @DisplayName("旧 chat/completions 端点自动切换为 responses")
    void testUrlFromChatCompletions() throws Exception {
        assertEquals("https://api.deepseek.com/v1/responses", invokeUrlBuilder("https://api.deepseek.com/v1/chat/completions"));
    }

    // ======================== 请求体构建 ========================

    @Test
    @DisplayName("system 消息摘出拼 instructions，其余消息作为 input 直传")
    void testBodyInstructions() throws Exception {
        JsonObject body = invokeBodyBuilder(openAiStyleMessages(), "gpt-5.1", false);
        assertEquals("gpt-5.1", body.get("model").getAsString());
        assertEquals("系统提示词A", body.get("instructions").getAsString());
        assertEquals(1, body.getAsJsonArray("input").size());
        assertEquals("user", body.getAsJsonArray("input").get(0).getAsJsonObject().get("role").getAsString());
        assertEquals(10000, body.get("max_output_tokens").getAsInt());
        assertFalse(body.has("stream"));
        assertFalse(body.has("max_tokens"), "Responses 协议不得携带 chat/completions 的 max_tokens 字段");
    }

    @Test
    @DisplayName("stream=true 时带 stream 字段")
    void testBodyStreamFlag() throws Exception {
        JsonObject body = invokeBodyBuilder(openAiStyleMessages(), "gpt-5.1", true);
        assertTrue(body.get("stream").getAsBoolean());
    }

    @Test
    @DisplayName("会话级 prompt_cache_key 附加到请求体")
    void testBodyPromptCacheKey() throws Exception {
        Method m = LLMClient.class.getDeclaredMethod("buildResponsesBody", JsonArray.class, String.class, boolean.class, String.class);
        m.setAccessible(true);
        JsonObject body = (JsonObject) m.invoke(client, openAiStyleMessages(), "gpt-5.1", true, "fh-session-123");
        assertEquals("fh-session-123", body.get("prompt_cache_key").getAsString());
    }

    @Test
    @DisplayName("无缓存键时不发 prompt_cache_key（标题生成等一次性调用）")
    void testBodyNoPromptCacheKey() throws Exception {
        JsonObject body = invokeBodyBuilder(openAiStyleMessages(), "gpt-5.1", true);
        assertFalse(body.has("prompt_cache_key"));
    }

    @Test
    @DisplayName("Responses response.completed 的 cached_tokens 映射为命中")
    void testSseResponsesCacheUsage() throws Exception {
        newHandler();
        feed("{\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":3500,\"output_tokens\":20,\"input_tokens_details\":{\"cached_tokens\":3328}}}}");
        java.lang.reflect.Field fHit = StreamingHandler.class.getDeclaredField("pendingUsageCacheHit");
        fHit.setAccessible(true);
        java.lang.reflect.Field fMiss = StreamingHandler.class.getDeclaredField("pendingUsageCacheMiss");
        fMiss.setAccessible(true);
        assertEquals(3328L, fHit.getLong(handler));
        assertEquals(172L, fMiss.getLong(handler));
    }

    // ======================== 非流式响应解析 ========================

    @Test
    @DisplayName("output 数组的 output_text 解析为正文")
    void testParseOutputText() {
        AIResponse response = parser.parseResponse(parse("""
            {"output":[{"type":"reasoning","summary":[{"type":"summary_text","text":"推理摘要"}]},
                       {"type":"message","content":[{"type":"output_text","text":"Responses 正文"}]}],"status":"completed"}
            """));
        assertNotNull(response);
        assertEquals("Responses 正文", response.getContent());
        assertEquals("推理摘要", response.getThought());
    }

    @Test
    @DisplayName("function_call 项解析为原生函数调用")
    void testParseFunctionCall() {
        AIResponse response = parser.parseResponse(parse("""
            {"output":[{"type":"function_call","call_id":"call_1","name":"run","arguments":"{\\"command\\":\\"hi\\"}"}],"status":"completed"}
            """));
        assertNotNull(response);
        assertEquals(1, response.getToolCalls().size());
        NativeToolCall call = response.getToolCalls().get(0);
        assertEquals("call_1", call.id());
        assertEquals("run", call.name());
        assertEquals("{\"command\":\"hi\"}", call.argumentsJson());
    }

    @Test
    @DisplayName("usage 使用 input_tokens/output_tokens 字段名")
    void testParseUsage() {
        AIResponse response = parser.parseResponse(parse("""
            {"output":[{"type":"message","content":[{"type":"output_text","text":"回复"}]}],
             "status":"completed","usage":{"input_tokens":300,"output_tokens":77}}
            """));
        assertNotNull(response);
        assertEquals(300, response.getPromptTokens());
        assertEquals(77, response.getCompletionTokens());
    }

    @Test
    @DisplayName("status=incomplete + max_output_tokens 映射为截断")
    void testParseTruncation() {
        AIResponse response = parser.parseResponse(parse("""
            {"output":[{"type":"message","content":[{"type":"output_text","text":"被截断"}]}],
             "status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}
            """));
        assertNotNull(response);
        assertTrue(response.isTruncated());
    }

    // ======================== 流式 SSE 事件（官方扁平 payload） ========================

    private Object feed(String json) throws Exception {
        Method m = StreamingHandler.class.getDeclaredMethod("extractTextFromSSE", String.class);
        m.setAccessible(true);
        return m.invoke(handler, json);
    }

    private void finalizeCalls() throws Exception {
        Method m = StreamingHandler.class.getDeclaredMethod("finalizeNativeToolCalls");
        m.setAccessible(true);
        m.invoke(handler);
    }

    private void newHandler() {
        FancyHelper plugin = Mockito.mock(FancyHelper.class);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("TestLogger"));
        org.bukkit.entity.Player player = Mockito.mock(org.bukkit.entity.Player.class);
        when(plugin.getConfigManager()).thenReturn(configManager);
        handler = new StreamingHandler(plugin, player);
    }

    @Test
    @DisplayName("顶层 delta 的 output_text.delta 提取正文")
    void testSseFlatTextDelta() throws Exception {
        newHandler();
        Object chunk = feed("{\"type\":\"response.output_text.delta\",\"delta\":\"官方\"}");
        assertEquals("官方", chunk);
    }

    @Test
    @DisplayName("嵌套 data.delta（CloudFlare 形态）仍然兼容")
    void testSseNestedDataDelta() throws Exception {
        newHandler();
        Object chunk = feed("{\"type\":\"response.output_text.delta\",\"data\":{\"delta\":\"CF\"}}");
        assertEquals("CF", chunk);
    }

    @Test
    @DisplayName("reasoning_summary_text.delta 累积思考内容，切到正文触发思考结束回调")
    void testSseReasoningSummaryDelta() throws Exception {
        newHandler();
        String sse = "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"摘要\"}\n\n"
                   + "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"推理\"}\n\n"
                   + "data: {\"type\":\"response.output_text.delta\",\"delta\":\"官方正文\"}\n\n"
                   + "data: {\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":50,\"output_tokens\":20}}}\n\n";
        String full = runStream(sse);
        assertEquals("官方正文", full);
        assertEquals("摘要推理", handler.getThoughtContent());
        assertTrue(handler.hasReasoningCompleteFired());
    }

    /** 通过真实 SSE 字节流驱动 processStream（思考结束回调在主循环里触发，需端到端验证）。 */
    private String runStream(String sseBody) throws Exception {
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<InputStream> response =
                (java.net.http.HttpResponse<InputStream>) Mockito.mock(java.net.http.HttpResponse.class);
        Mockito.when(response.body()).thenReturn(new java.io.ByteArrayInputStream(sseBody.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return handler.processStream(response);
    }

    @Test
    @DisplayName("output_item.added + function_call_arguments.delta 按 output_index 归并")
    void testSseFunctionCallAccumulation() throws Exception {
        newHandler();
        feed("{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"function_call\",\"call_id\":\"call_9\",\"name\":\"search\",\"arguments\":\"\"}}");
        feed("{\"type\":\"response.function_call_arguments.delta\",\"output_index\":0,\"delta\":\"{\\\"query\\\":\\\"x\\\"\"}");
        feed("{\"type\":\"response.function_call_arguments.delta\",\"output_index\":0,\"delta\":\"}\"}");
        feed("{\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":50,\"output_tokens\":20}}}");
        finalizeCalls();
        List<NativeToolCall> calls = handler.getNativeToolCalls();
        assertEquals(1, calls.size());
        assertEquals("search", calls.get(0).name());
        assertEquals("call_9", calls.get(0).id());
        assertEquals("{\"query\":\"x\"}", calls.get(0).argumentsJson());
        java.lang.reflect.Field fIn = StreamingHandler.class.getDeclaredField("pendingUsageInput");
        fIn.setAccessible(true);
        java.lang.reflect.Field fOut = StreamingHandler.class.getDeclaredField("pendingUsageOutput");
        fOut.setAccessible(true);
        assertEquals(50L, fIn.getLong(handler));
        assertEquals(20L, fOut.getLong(handler));
    }

    // ======================== 真实事件序列（DeepSeek Responses 端点抓包的形态，官方 OpenAI 同一套事件） ========================

    /**
     * 生命周期事件（created / in_progress / *.added / *.done）只是通知，却带着该部分的完整文本。
     * 此前它们没有专门分支，掉进通用提取规则：created / in_progress 抛异常刷堆栈，
     * reasoning_text.done 把完整思考当正文吐出，output_text.done 让正文再重复一遍。
     */
    private static final String REAL_SHAPED_TEXT_STREAM =
              "event: response.created\n"
            + "data: {\"type\":\"response.created\",\"sequence_number\":0,\"response\":{\"id\":\"resp_1\",\"object\":\"response\",\"status\":\"in_progress\",\"instructions\":\"You are a catgirl assistant.\",\"model\":\"deepseek-flash\",\"output\":[],\"usage\":null}}\n\n"
            + "event: response.in_progress\n"
            + "data: {\"type\":\"response.in_progress\",\"sequence_number\":1,\"response\":{\"id\":\"resp_1\",\"object\":\"response\",\"status\":\"in_progress\",\"instructions\":\"You are a catgirl assistant.\",\"model\":\"deepseek-flash\",\"output\":[],\"usage\":null}}\n\n"
            + "event: response.output_item.added\n"
            + "data: {\"type\":\"response.output_item.added\",\"output_index\":0,\"sequence_number\":2,\"item\":{\"type\":\"reasoning\",\"id\":\"item_0\",\"status\":\"in_progress\",\"summary\":[]}}\n\n"
            + "event: response.content_part.added\n"
            + "data: {\"type\":\"response.content_part.added\",\"item_id\":\"item_0\",\"output_index\":0,\"content_index\":0,\"sequence_number\":3,\"part\":{\"type\":\"reasoning_text\",\"text\":\"\"}}\n\n"
            + "event: response.reasoning_text.delta\n"
            + "data: {\"type\":\"response.reasoning_text.delta\",\"item_id\":\"item_0\",\"output_index\":0,\"content_index\":0,\"delta\":\"玩家在问好，\",\"sequence_number\":4}\n\n"
            + "event: response.reasoning_text.delta\n"
            + "data: {\"type\":\"response.reasoning_text.delta\",\"item_id\":\"item_0\",\"output_index\":0,\"content_index\":0,\"delta\":\"直接回一句。\",\"sequence_number\":5}\n\n"
            + "event: response.reasoning_text.done\n"
            + "data: {\"type\":\"response.reasoning_text.done\",\"item_id\":\"item_0\",\"output_index\":0,\"content_index\":0,\"sequence_number\":6,\"text\":\"玩家在问好，直接回一句。\"}\n\n"
            + "event: response.content_part.done\n"
            + "data: {\"type\":\"response.content_part.done\",\"item_id\":\"item_0\",\"output_index\":0,\"content_index\":0,\"sequence_number\":7,\"part\":{\"type\":\"reasoning_text\",\"text\":\"玩家在问好，直接回一句。\"}}\n\n"
            + "event: response.output_item.done\n"
            + "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"sequence_number\":8,\"item\":{\"type\":\"reasoning\",\"id\":\"item_0\",\"status\":\"completed\",\"content\":[{\"type\":\"reasoning_text\",\"text\":\"玩家在问好，直接回一句。\"}]}}\n\n"
            + "event: response.output_item.added\n"
            + "data: {\"type\":\"response.output_item.added\",\"output_index\":1,\"sequence_number\":9,\"item\":{\"type\":\"message\",\"id\":\"item_1\",\"status\":\"in_progress\",\"role\":\"assistant\",\"content\":[]}}\n\n"
            + "event: response.content_part.added\n"
            + "data: {\"type\":\"response.content_part.added\",\"item_id\":\"item_1\",\"output_index\":1,\"content_index\":0,\"sequence_number\":10,\"part\":{\"type\":\"output_text\",\"annotations\":[],\"text\":\"\"}}\n\n"
            + "event: response.output_text.delta\n"
            + "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"item_1\",\"output_index\":1,\"content_index\":0,\"delta\":\"你好喵～\",\"sequence_number\":11}\n\n"
            + "event: response.output_text.delta\n"
            + "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"item_1\",\"output_index\":1,\"content_index\":0,\"delta\":\"今天想做什么？\",\"sequence_number\":12}\n\n"
            + "event: response.output_text.done\n"
            + "data: {\"type\":\"response.output_text.done\",\"item_id\":\"item_1\",\"output_index\":1,\"content_index\":0,\"sequence_number\":13,\"text\":\"你好喵～今天想做什么？\"}\n\n"
            + "event: response.content_part.done\n"
            + "data: {\"type\":\"response.content_part.done\",\"item_id\":\"item_1\",\"output_index\":1,\"content_index\":0,\"sequence_number\":14,\"part\":{\"type\":\"output_text\",\"annotations\":[],\"text\":\"你好喵～今天想做什么？\"}}\n\n"
            + "event: response.output_item.done\n"
            + "data: {\"type\":\"response.output_item.done\",\"output_index\":1,\"sequence_number\":15,\"item\":{\"type\":\"message\",\"id\":\"item_1\",\"status\":\"completed\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"annotations\":[],\"text\":\"你好喵～今天想做什么？\"}]}}\n\n"
            + "event: response.completed\n"
            + "data: {\"type\":\"response.completed\",\"sequence_number\":16,\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"你好喵～今天想做什么？\"}]}],\"usage\":{\"input_tokens\":50,\"output_tokens\":8,\"input_tokens_details\":{\"cached_tokens\":32}}}}\n\n"
            + "data: [DONE]\n\n";

    /** 收集 TestLogger 的 WARN 及以上记录；tearDown 时摘除，免得挂到后面的测试上。 */
    private final List<Handler> attachedHandlers = new ArrayList<>();

    private List<String> attachWarningCollector() {
        List<String> warnings = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger("TestLogger").addHandler(handler);
        attachedHandlers.add(handler);
        return warnings;
    }

    @org.junit.jupiter.api.AfterEach
    void detachWarningCollectors() {
        for (Handler h : attachedHandlers) {
            Logger.getLogger("TestLogger").removeHandler(h);
        }
        attachedHandlers.clear();
    }

    @Test
    @DisplayName("真实事件序列的完整流：正文只出一次、思考不混进正文、生命周期事件不抛异常也不刷 WARN")
    void testRealShapedTextStream() throws Exception {
        newHandler();
        List<String> warnings = attachWarningCollector();
        String full = runStream(REAL_SHAPED_TEXT_STREAM);
        assertEquals("你好喵～今天想做什么？", full);
        assertEquals("stop", handler.getFinishReason());
        assertEquals("玩家在问好，直接回一句。", handler.getThoughtContent());
        assertTrue(handler.hasReasoningCompleteFired(), "首个正文增量应触发思考结束");
        assertTrue(warnings.isEmpty(), "不应有 WARN: " + warnings);
    }

    @Test
    @DisplayName("真实事件序列的工具调用流：参数增量与 done 里的完整参数不重复拼接")
    void testRealShapedToolCallStream() throws Exception {
        newHandler();
        List<String> warnings = attachWarningCollector();
        String full = runStream(
                  "event: response.output_item.added\n"
                + "data: {\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"message\",\"id\":\"item_0\",\"role\":\"assistant\",\"content\":[]}}\n\n"
                + "event: response.output_text.delta\n"
                + "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"item_0\",\"output_index\":0,\"content_index\":0,\"delta\":\"我来\"}\n\n"
                + "event: response.output_text.delta\n"
                + "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"item_0\",\"output_index\":0,\"content_index\":0,\"delta\":\"查一下喵～\"}\n\n"
                + "event: response.output_text.done\n"
                + "data: {\"type\":\"response.output_text.done\",\"item_id\":\"item_0\",\"output_index\":0,\"content_index\":0,\"text\":\"我来查一下喵～\"}\n\n"
                + "event: response.output_item.added\n"
                + "data: {\"type\":\"response.output_item.added\",\"output_index\":1,\"item\":{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_1\",\"name\":\"run\",\"arguments\":\"\"}}\n\n"
                + "event: response.function_call_arguments.delta\n"
                + "data: {\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_1\",\"output_index\":1,\"delta\":\"{\\\"command\\\": \\\"time\"}\n\n"
                + "event: response.function_call_arguments.delta\n"
                + "data: {\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_1\",\"output_index\":1,\"delta\":\" query \"}\n\n"
                + "event: response.function_call_arguments.delta\n"
                + "data: {\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_1\",\"output_index\":1,\"delta\":\"gametime\\\"}\"}\n\n"
                + "event: response.function_call_arguments.done\n"
                + "data: {\"type\":\"response.function_call_arguments.done\",\"item_id\":\"fc_1\",\"output_index\":1,\"arguments\":\"{\\\"command\\\": \\\"time query gametime\\\"}\"}\n\n"
                + "event: response.output_item.done\n"
                + "data: {\"type\":\"response.output_item.done\",\"output_index\":1,\"item\":{\"type\":\"function_call\",\"id\":\"fc_1\",\"call_id\":\"call_1\",\"name\":\"run\",\"arguments\":\"{\\\"command\\\": \\\"time query gametime\\\"}\"}}\n\n"
                + "event: response.completed\n"
                // 真实流的 completed 事件带完整的 response.output，函数调用项也在里面
                + "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\","
                + "\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"我来查一下喵～\"}]},"
                + "{\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"run\",\"arguments\":\"{\\\"command\\\": \\\"time query gametime\\\"}\"}],"
                + "\"usage\":{\"input_tokens\":50,\"output_tokens\":30}}}\n\n"
                + "data: [DONE]\n\n");
        assertEquals("我来查一下喵～", full);
        assertEquals("tool_calls", handler.getFinishReason());
        finalizeCalls();
        List<NativeToolCall> calls = handler.getNativeToolCalls();
        assertEquals(1, calls.size());
        assertEquals("run", calls.get(0).name());
        assertEquals("call_1", calls.get(0).id());
        assertEquals("{\"command\": \"time query gametime\"}", calls.get(0).argumentsJson());
        assertTrue(warnings.isEmpty(), "不应有 WARN: " + warnings);
    }

    @Test
    @DisplayName("output_text.done 只在这一段没收到过增量时才作为整段正文兜底")
    void testSseTextDoneOnlyAsFallback() throws Exception {
        newHandler();
        assertEquals("整段文本", feed("{\"type\":\"response.output_text.done\",\"output_index\":0,\"content_index\":0,\"text\":\"整段文本\"}"));

        // 同一段已经给过增量：done 里的完整副本忽略；另一段没给过增量：照常兜底
        newHandler();
        assertEquals("增", feed("{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"增\"}"));
        assertEquals("量", feed("{\"type\":\"response.output_text.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"量\"}"));
        assertNull(feed("{\"type\":\"response.output_text.done\",\"output_index\":0,\"content_index\":0,\"text\":\"增量\"}"));
        assertEquals("第二段", feed("{\"type\":\"response.output_text.done\",\"output_index\":1,\"content_index\":0,\"text\":\"第二段\"}"));
    }

    @Test
    @DisplayName("工具调用没有参数增量时，done 事件里的完整参数作为兜底")
    void testToolCallDoneEventsAsFallback() throws Exception {
        newHandler();
        feed("{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"function_call\",\"call_id\":\"call_1\",\"name\":\"run\",\"arguments\":\"\"}}");
        feed("{\"type\":\"response.function_call_arguments.done\",\"output_index\":0,\"arguments\":\"{\\\"command\\\":\\\"say hi\\\"}\"}");
        finalizeCalls();
        assertEquals("{\"command\":\"say hi\"}", handler.getNativeToolCalls().get(0).argumentsJson());

        newHandler();
        feed("{\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"function_call\",\"call_id\":\"call_2\",\"name\":\"search\",\"arguments\":\"{\\\"query\\\":\\\"x\\\"}\"}}");
        finalizeCalls();
        NativeToolCall call = handler.getNativeToolCalls().get(0);
        assertEquals("search", call.name());
        assertEquals("call_2", call.id());
        assertEquals("{\"query\":\"x\"}", call.argumentsJson());
    }

    @Test
    @DisplayName("生命周期事件逐个喂入都不产生正文、不抛异常、不刷 WARN")
    void testLifecycleEventsAreIgnored() throws Exception {
        newHandler();
        List<String> warnings = attachWarningCollector();
        String[] events = {
                "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_1\",\"object\":\"response\",\"status\":\"in_progress\"}}",
                "{\"type\":\"response.in_progress\",\"response\":{\"id\":\"resp_1\",\"object\":\"response\",\"status\":\"in_progress\"}}",
                "{\"type\":\"response.queued\",\"response\":{\"id\":\"resp_1\",\"object\":\"response\",\"status\":\"queued\"}}",
                "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"item_0\"}}",
                "{\"type\":\"response.content_part.added\",\"output_index\":0,\"part\":{\"type\":\"reasoning_text\",\"text\":\"\"}}",
                "{\"type\":\"response.reasoning_text.done\",\"output_index\":0,\"text\":\"完整思考\"}",
                "{\"type\":\"response.reasoning_summary_part.added\",\"part\":{\"type\":\"summary_text\",\"text\":\"\"}}",
                "{\"type\":\"response.reasoning_summary_text.done\",\"text\":\"摘要全文\"}",
                "{\"type\":\"response.content_part.done\",\"part\":{\"type\":\"reasoning_text\",\"text\":\"完整思考\"}}",
                "{\"type\":\"response.output_item.done\",\"item\":{\"type\":\"reasoning\",\"content\":[{\"type\":\"reasoning_text\",\"text\":\"完整思考\"}]}}",
                "{\"type\":\"response.content_part.done\",\"part\":{\"type\":\"output_text\",\"text\":\"完整正文\"}}",
                "{\"type\":\"response.output_item.done\",\"item\":{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"完整正文\"}]}}",
                "{\"type\":\"response.output_text.annotation.added\",\"annotation\":{\"type\":\"url_citation\"}}",
                "{\"type\":\"response.function_call_arguments.done\",\"output_index\":0,\"arguments\":\"\"}",
        };
        for (String event : events) {
            assertNull(feed(event), event);
        }
        assertEquals("", handler.getThoughtContent());
        assertTrue(warnings.isEmpty(), "不应有 WARN: " + warnings);
    }

    @Test
    @DisplayName("response.refusal.delta 的拒答文案作为正文")
    void testRefusalDeltaIsText() throws Exception {
        newHandler();
        assertEquals("这个我帮不了。", feed("{\"type\":\"response.refusal.delta\",\"output_index\":0,\"content_index\":0,\"delta\":\"这个我帮不了。\"}"));
    }

    @Test
    @DisplayName("CloudFlare 嵌套形态（data.*）沿用原有行为")
    void testCloudFlareNestedEventsStillWork() throws Exception {
        newHandler();
        String full = runStream("data: {\"type\":\"response.reasoning.delta\",\"data\":{\"delta\":\"想想\"}}\n\n"
                + "data: {\"type\":\"response.output_text.delta\",\"data\":{\"delta\":\"CF正文\"}}\n\n"
                + "data: {\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":5,\"output_tokens\":3}}}\n\n");
        assertEquals("CF正文", full);
        assertEquals("想想", handler.getThoughtContent());

        newHandler();
        assertEquals("整段CF", feed("{\"type\":\"response.output_text.done\",\"data\":{\"text\":\"整段CF\"}}"));

        newHandler();
        feed("{\"type\":\"response.output_item.added\",\"data\":{\"output_index\":0,\"item\":{\"type\":\"function_call\",\"call_id\":\"c\",\"name\":\"run\",\"arguments\":\"\"}}}");
        feed("{\"type\":\"response.function_call_arguments.delta\",\"data\":{\"output_index\":0,\"delta\":\"{\\\"a\\\":1}\"}}");
        finalizeCalls();
        assertEquals("{\"a\":1}", handler.getNativeToolCalls().get(0).argumentsJson());
    }

    @Test
    @DisplayName("无类型字段的非流式 Responses 响应仍走回退解析")
    void testUntypedNonStreamingBodyStillParsed() throws Exception {
        newHandler();
        String full = runStream("{\"id\":\"resp_1\",\"object\":\"response\",\"status\":\"completed\","
                + "\"output\":[{\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"整段回复\"}]}]}");
        assertEquals("整段回复", full);
    }
}
