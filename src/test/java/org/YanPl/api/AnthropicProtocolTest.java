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

@DisplayName("Anthropic Messages 协议测试")
class AnthropicProtocolTest {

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
        when(configManager.getAnthropicMaxTokens()).thenReturn(8192);
        when(configManager.getFancyTemperature()).thenReturn(null);
        client = new LLMClient(plugin);
    }

    private JsonObject parse(String json) {
        return gson.fromJson(json, JsonObject.class);
    }

    private String invokeUrlBuilder(String methodName, String apiUrl) throws Exception {
        Method m = LLMClient.class.getDeclaredMethod(methodName, String.class);
        m.setAccessible(true);
        return (String) m.invoke(client, apiUrl);
    }

    private JsonObject invokeBodyBuilder(String methodName, JsonArray messages, String model, boolean stream) throws Exception {
        Method m = LLMClient.class.getDeclaredMethod(methodName, JsonArray.class, String.class, boolean.class);
        m.setAccessible(true);
        return (JsonObject) m.invoke(client, messages, model, stream);
    }

    private JsonArray openAiStyleMessages() {
        JsonArray messages = new JsonArray();
        JsonObject system = new JsonObject();
        system.addProperty("role", "system");
        system.addProperty("content", "系统提示词A");
        messages.add(system);
        JsonObject system2 = new JsonObject();
        system2.addProperty("role", "system");
        system2.addProperty("content", "系统提示词B");
        messages.add(system2);
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.addProperty("content", "你好");
        messages.add(user);
        JsonObject assistant = new JsonObject();
        assistant.addProperty("role", "assistant");
        assistant.addProperty("content", "你好呀");
        messages.add(assistant);
        JsonObject user2 = new JsonObject();
        user2.addProperty("role", "user");
        user2.addProperty("content", "再见");
        messages.add(user2);
        return messages;
    }

    // ======================== 端点补全 ========================

    @Test
    @DisplayName("裸域名自动补全 /v1/messages")
    void testUrlBareHost() throws Exception {
        assertEquals("https://api.anthropic.com/v1/messages", invokeUrlBuilder("buildAnthropicApiUrl", "https://api.anthropic.com"));
    }

    @Test
    @DisplayName("带 /v1 的地址补全 /messages")
    void testUrlWithV1() throws Exception {
        assertEquals("https://gateway.example.com/v1/messages", invokeUrlBuilder("buildAnthropicApiUrl", "https://gateway.example.com/v1"));
    }

    @Test
    @DisplayName("完整端点保持原样")
    void testUrlFullEndpoint() throws Exception {
        assertEquals("https://gateway.example.com/v1/messages", invokeUrlBuilder("buildAnthropicApiUrl", "https://gateway.example.com/v1/messages"));
    }

    @Test
    @DisplayName("带路径前缀的网关补全 /v1/messages")
    void testUrlGatewayPrefix() throws Exception {
        assertEquals("https://relay.example.com/anthropic/v1/messages", invokeUrlBuilder("buildAnthropicApiUrl", "https://relay.example.com/anthropic"));
    }

    // ======================== 请求体构建 ========================

    @Test
    @DisplayName("system 消息摘出拼顶层，user/assistant 直传")
    void testBodySystemTopLevel() throws Exception {
        JsonObject body = invokeBodyBuilder("buildAnthropicBody", openAiStyleMessages(), "claude-sonnet-4-5", false);
        assertEquals("claude-sonnet-4-5", body.get("model").getAsString());
        assertEquals("系统提示词A\n\n系统提示词B", body.get("system").getAsString());
        assertEquals(8192, body.get("max_tokens").getAsInt());
        assertEquals(3, body.getAsJsonArray("messages").size());
        assertFalse(body.has("stream"));
        // messages 中不得再残留 system
        for (var el : body.getAsJsonArray("messages")) {
            assertNotEquals("system", el.getAsJsonObject().get("role").getAsString());
        }
    }

    @Test
    @DisplayName("stream=true 时带 stream 字段")
    void testBodyStreamFlag() throws Exception {
        JsonObject body = invokeBodyBuilder("buildAnthropicBody", openAiStyleMessages(), "claude-sonnet-4-5", true);
        assertTrue(body.get("stream").getAsBoolean());
    }

    @Test
    @DisplayName("temperature 超出 Anthropic 范围时钳制到 1.0")
    void testTemperatureClamped() throws Exception {
        when(configManager.getFancyTemperature()).thenReturn(1.4);
        JsonObject body = invokeBodyBuilder("buildAnthropicBody", openAiStyleMessages(), "claude-sonnet-4-5", false);
        assertEquals(1.0, body.get("temperature").getAsDouble(), 1e-9);
    }

    @Test
    @DisplayName("temperature 未配置时不发送字段")
    void testTemperatureAbsent() throws Exception {
        when(configManager.getFancyTemperature()).thenReturn(null);
        JsonObject body = invokeBodyBuilder("buildAnthropicBody", openAiStyleMessages(), "claude-sonnet-4-5", false);
        assertFalse(body.has("temperature"));
    }

    // ======================== prompt caching ========================

    private JsonObject invokeBodyBuilderWithCaching(JsonArray messages, String model, boolean stream, boolean caching) throws Exception {
        Method m = LLMClient.class.getDeclaredMethod("buildAnthropicBody", JsonArray.class, String.class, boolean.class, boolean.class);
        m.setAccessible(true);
        return (JsonObject) m.invoke(client, messages, model, stream, caching);
    }

    @Test
    @DisplayName("开启缓存时 system 为带 cache_control 的块数组")
    void testCachingSystemBlock() throws Exception {
        JsonObject body = invokeBodyBuilderWithCaching(openAiStyleMessages(), "claude-sonnet-4-5", true, true);
        assertTrue(body.get("system").isJsonArray(), "system 应为块数组才能挂 cache_control");
        JsonObject sysBlock = body.getAsJsonArray("system").get(0).getAsJsonObject();
        assertEquals("text", sysBlock.get("type").getAsString());
        assertEquals("系统提示词A\n\n系统提示词B", sysBlock.get("text").getAsString());
        assertEquals("ephemeral", sysBlock.getAsJsonObject("cache_control").get("type").getAsString());
    }

    @Test
    @DisplayName("开启缓存时最后一条消息内容为带 cache_control 的块数组")
    void testCachingLastMessageBreakpoint() throws Exception {
        JsonObject body = invokeBodyBuilderWithCaching(openAiStyleMessages(), "claude-sonnet-4-5", true, true);
        JsonArray messages = body.getAsJsonArray("messages");
        JsonObject last = messages.get(messages.size() - 1).getAsJsonObject();
        assertTrue(last.get("content").isJsonArray(), "末条消息 content 应为块数组");
        JsonObject block = last.getAsJsonArray("content").get(0).getAsJsonObject();
        assertEquals("再见", block.get("text").getAsString());
        assertEquals("ephemeral", block.getAsJsonObject("cache_control").get("type").getAsString());
    }

    @Test
    @DisplayName("不开启缓存时不发 cache_control（标题生成等一次性调用）")
    void testCachingDisabled() throws Exception {
        JsonObject body = invokeBodyBuilderWithCaching(openAiStyleMessages(), "claude-sonnet-4-5", false, false);
        assertFalse(gson.toJson(body).contains("cache_control"));
        assertTrue(body.get("system").isJsonPrimitive());
    }

    @Test
    @DisplayName("Anthropic message_start 缓存字段映射为命中/未命中")
    void testSseAnthropicCacheUsage() throws Exception {
        newHandler();
        feed("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,\"cache_creation_input_tokens\":50,\"cache_read_input_tokens\":3200}}}");
        java.lang.reflect.Field fIn = StreamingHandler.class.getDeclaredField("pendingUsageInput");
        fIn.setAccessible(true);
        java.lang.reflect.Field fHit = StreamingHandler.class.getDeclaredField("pendingUsageCacheHit");
        fHit.setAccessible(true);
        java.lang.reflect.Field fMiss = StreamingHandler.class.getDeclaredField("pendingUsageCacheMiss");
        fMiss.setAccessible(true);
        assertEquals(3350L, fIn.getLong(handler), "prompt 总量应为三段之和");
        assertEquals(3200L, fHit.getLong(handler));
        assertEquals(150L, fMiss.getLong(handler), "未命中 = input + cache_creation");
    }

    // ======================== 非流式响应解析 ========================

    @Test
    @DisplayName("text 块解析为正文")
    void testParseTextBlock() {
        AIResponse response = parser.parseResponse(parse("""
            {"type":"message","content":[{"type":"text","text":"Claude 回复"}],"stop_reason":"end_turn"}
            """));
        assertNotNull(response);
        assertEquals("Claude 回复", response.getContent());
        assertFalse(response.isTruncated());
    }

    @Test
    @DisplayName("thinking 块解析为思考")
    void testParseThinkingBlock() {
        AIResponse response = parser.parseResponse(parse("""
            {"type":"message","content":[{"type":"thinking","thinking":"内心戏"},{"type":"text","text":"正文"}],"stop_reason":"end_turn"}
            """));
        assertNotNull(response);
        assertEquals("正文", response.getContent());
        assertEquals("内心戏", response.getThought());
    }

    @Test
    @DisplayName("tool_use 块解析为原生函数调用（input 对象转 JSON 字符串）")
    void testParseToolUseBlock() {
        AIResponse response = parser.parseResponse(parse("""
            {"type":"message","content":[{"type":"tool_use","id":"toolu_01","name":"run","input":{"command":"say hi"}}],"stop_reason":"tool_use"}
            """));
        assertNotNull(response);
        assertNotNull(response.getToolCalls());
        assertEquals(1, response.getToolCalls().size());
        NativeToolCall call = response.getToolCalls().get(0);
        assertEquals("toolu_01", call.id());
        assertEquals("run", call.name());
        assertEquals("{\"command\":\"say hi\"}", call.argumentsJson());
    }

    @Test
    @DisplayName("stop_reason=max_tokens 映射为截断")
    void testParseTruncation() {
        AIResponse response = parser.parseResponse(parse("""
            {"type":"message","content":[{"type":"text","text":"被截断的内容"}],"stop_reason":"max_tokens"}
            """));
        assertNotNull(response);
        assertTrue(response.isTruncated());
    }

    @Test
    @DisplayName("stop_reason=end_turn / tool_use 不算截断")
    void testParseNormalStopNotTruncated() {
        AIResponse endTurn = parser.parseResponse(parse("""
            {"type":"message","content":[{"type":"text","text":"正常回复"}],"stop_reason":"end_turn"}
            """));
        assertNotNull(endTurn);
        assertFalse(endTurn.isTruncated());
        assertEquals("正常回复", endTurn.getContent());

        AIResponse toolUse = parser.parseResponse(parse("""
            {"type":"message","content":[{"type":"tool_use","id":"toolu_03","name":"run","input":{"command":"say hi"}}],"stop_reason":"tool_use"}
            """));
        assertNotNull(toolUse);
        assertFalse(toolUse.isTruncated());
        assertEquals(1, toolUse.getToolCalls().size());
    }

    @Test
    @DisplayName("stop_reason 统一成 OpenAI 叫法：上层只按 stop/length/tool_calls/content_filter 判断")
    void testStopReasonNormalized() throws Exception {
        Method m = ResponseParser.class.getDeclaredMethod("extractFinishReason", JsonObject.class);
        m.setAccessible(true);
        assertEquals("stop", m.invoke(parser, parse("{\"content\":[],\"stop_reason\":\"end_turn\"}")));
        assertEquals("stop", m.invoke(parser, parse("{\"content\":[],\"stop_reason\":\"stop_sequence\"}")));
        assertEquals("stop", m.invoke(parser, parse("{\"content\":[],\"stop_reason\":\"pause_turn\"}")));
        assertEquals("tool_calls", m.invoke(parser, parse("{\"content\":[],\"stop_reason\":\"tool_use\"}")));
        assertEquals("length", m.invoke(parser, parse("{\"content\":[],\"stop_reason\":\"max_tokens\"}")));
        assertEquals("content_filter", m.invoke(parser, parse("{\"content\":[],\"stop_reason\":\"refusal\"}")));
        assertNull(m.invoke(parser, parse("{\"content\":[]}")));
    }

    @Test
    @DisplayName("Anthropic 全部停止原因映射后都落在 CLIManager 认得的取值里")
    void testEveryAnthropicStopReasonIsKnownToCli() {
        // CLIManager.handleStreamFinishReason 显式处理的取值；其余都会按"未预期的结束原因"记 WARN
        java.util.Set<String> known = new java.util.HashSet<>(java.util.Arrays.asList(
                "stop", "length", "tool_calls", "content_filter", "insufficient_system_resource"));
        for (String stopReason : new String[]{"end_turn", "max_tokens", "stop_sequence", "tool_use", "pause_turn", "refusal"}) {
            assertTrue(known.contains(ResponseParser.normalizeAnthropicStopReason(stopReason)), stopReason);
        }
        // 未知值不吞掉：原样透出，让上层 WARN 把它暴露出来
        assertEquals("some_future_reason", ResponseParser.normalizeAnthropicStopReason("some_future_reason"));
        assertNull(ResponseParser.normalizeAnthropicStopReason(null));
    }

    @Test
    @DisplayName("usage 使用 input_tokens/output_tokens 字段名")
    void testParseUsage() {
        AIResponse response = parser.parseResponse(parse("""
            {"type":"message","content":[{"type":"text","text":"回复"}],"stop_reason":"end_turn","usage":{"input_tokens":123,"output_tokens":45}}
            """));
        assertNotNull(response);
        assertEquals(123, response.getPromptTokens());
        assertEquals(45, response.getCompletionTokens());
    }

    @Test
    @DisplayName("纯 tool_use 无正文也返回非 null")
    void testParseToolUseOnly() {
        AIResponse response = parser.parseResponse(parse("""
            {"type":"message","content":[{"type":"tool_use","id":"toolu_02","name":"search","input":{"query":"x"}}],"stop_reason":"tool_use"}
            """));
        assertNotNull(response);
        assertTrue(response.getContent().isEmpty());
        assertEquals(1, response.getToolCalls().size());
    }

    // ======================== 流式 SSE 事件 ========================

    /** 喂一条 data JSON 给私有 extractTextFromSSE，返回其文本提取结果。 */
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
    @DisplayName("text_delta 增量提取正文")
    void testSseTextDelta() throws Exception {
        newHandler();
        feed("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100}}}");
        Object chunk = feed("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"你好\"}}");
        assertEquals("你好", chunk);
    }

    @Test
    @DisplayName("thinking_delta 累积思考内容，切到正文触发思考结束回调")
    void testSseThinkingDelta() throws Exception {
        newHandler();
        String sse = "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":42}}}\n\n"
                   + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\"}}\n\n"
                   + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"内心\"}}\n\n"
                   + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"戏\"}}\n\n"
                   + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"正文\"}}\n\n"
                   + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":7}}\n\n"
                   + "data: {\"type\":\"message_stop\"}\n\n";
        String full = runStream(sse);
        assertEquals("正文", full);
        assertEquals("内心戏", handler.getThoughtContent());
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
    @DisplayName("input_json_delta 跨块累积工具参数")
    void testSseInputJsonDelta() throws Exception {
        newHandler();
        feed("{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"run\"}}");
        feed("{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"comm\"}}");
        feed("{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"and\\\":\\\"say hi\\\"}\"}}");
        feed("{\"type\":\"message_stop\"}");
        finalizeCalls();
        List<NativeToolCall> calls = handler.getNativeToolCalls();
        assertEquals(1, calls.size());
        assertEquals("run", calls.get(0).name());
        assertEquals("toolu_1", calls.get(0).id());
        assertEquals("{\"command\":\"say hi\"}", calls.get(0).argumentsJson());
    }

    @Test
    @DisplayName("两个并行 tool_use 按 index 区分")
    void testSseParallelToolUse() throws Exception {
        newHandler();
        feed("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"search\"}}");
        feed("{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"t2\",\"name\":\"run\"}}");
        feed("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"query\\\":\\\"x\\\"}\"}}");
        feed("{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"command\\\":\\\"hi\\\"}\"}}");
        finalizeCalls();
        List<NativeToolCall> calls = handler.getNativeToolCalls();
        assertEquals(2, calls.size());
        assertEquals("search", calls.get(0).name());
        assertEquals("run", calls.get(1).name());
    }

    @Test
    @DisplayName("message_start/message_delta 的 usage 写入 pendingUsage")
    void testSseUsage() throws Exception {
        newHandler();
        feed("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":200}}}");
        feed("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":55}}");
        feed("{\"type\":\"ping\"}");
        feed("{\"type\":\"message_stop\"}");
        java.lang.reflect.Field fIn = StreamingHandler.class.getDeclaredField("pendingUsageInput");
        fIn.setAccessible(true);
        java.lang.reflect.Field fOut = StreamingHandler.class.getDeclaredField("pendingUsageOutput");
        fOut.setAccessible(true);
        java.lang.reflect.Field fSeen = StreamingHandler.class.getDeclaredField("usageSeen");
        fSeen.setAccessible(true);
        assertEquals(200L, fIn.getLong(handler));
        assertEquals(55L, fOut.getLong(handler));
        assertTrue(fSeen.getBoolean(handler));
    }
}
