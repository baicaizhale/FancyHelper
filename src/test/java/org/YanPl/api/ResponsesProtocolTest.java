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
import java.util.List;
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

    @Test
    @DisplayName("output_text.done 事件提取整段文本")
    void testSseTextDone() throws Exception {
        newHandler();
        Object chunk = feed("{\"type\":\"response.output_text.done\",\"text\":\"整段文本\"}");
        assertEquals("整段文本", chunk);
    }
}
