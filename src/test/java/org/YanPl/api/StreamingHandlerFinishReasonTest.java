package org.YanPl.api;

import org.YanPl.FancyHelper;
import org.YanPl.manager.ConfigManager;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * 流式结束原因（统一到 OpenAI 的 finish_reason 语义）。
 *
 * 此前流式路径不记录结束原因：输出被 max_tokens 截断、被内容过滤、因上游资源不足中断时，
 * 上层都当作正常完成。DeepSeek 等思考模型在思考阶段被打满时 finish_reason=length 且正文为空，
 * 玩家只听到一声完成提示音。
 */
@DisplayName("StreamingHandler 流式结束原因测试")
class StreamingHandlerFinishReasonTest {

    private StreamingHandler handler;

    @BeforeEach
    void setUp() {
        FancyHelper plugin = Mockito.mock(FancyHelper.class);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("TestLogger"));
        Player player = Mockito.mock(Player.class);
        when(plugin.getConfigManager()).thenReturn(Mockito.mock(ConfigManager.class));
        when(plugin.getConfigManager().getApiTimeoutSeconds()).thenReturn(120);
        handler = new StreamingHandler(plugin, player);
    }

    private void feed(String json) throws Exception {
        Method m = StreamingHandler.class.getDeclaredMethod("extractTextFromSSE", String.class);
        m.setAccessible(true);
        m.invoke(handler, json);
    }

    private void runStream(String sseBody) throws Exception {
        @SuppressWarnings("unchecked")
        HttpResponse<InputStream> response = (HttpResponse<InputStream>) Mockito.mock(HttpResponse.class);
        when(response.body()).thenReturn(new ByteArrayInputStream(sseBody.getBytes(StandardCharsets.UTF_8)));
        handler.processStream(response);
    }

    // ======================== OpenAI chat/completions ========================

    @Test
    @DisplayName("finish_reason=length 识别为截断")
    void testOpenAiLength() throws Exception {
        feed("{\"choices\":[{\"delta\":{\"content\":\"写到一半\"}}]}");
        feed("{\"choices\":[{\"delta\":{}}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20}}");
        feed("{\"choices\":[{\"delta\":{\"content\":\"\"},\"finish_reason\":\"length\"}]}");
        assertTrue(handler.isTruncated());
        assertEquals("length", handler.getFinishReason());
    }

    @Test
    @DisplayName("finish_reason=stop / tool_calls 不算截断")
    void testOpenAiNormalFinish() throws Exception {
        feed("{\"choices\":[{\"delta\":{\"content\":\"完整回复\"},\"finish_reason\":\"stop\"}]}");
        assertFalse(handler.isTruncated());
        assertEquals("stop", handler.getFinishReason());

        runStream("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"run\",\"arguments\":\"{}\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n");
        assertEquals("tool_calls", handler.getFinishReason());
        assertFalse(handler.isTruncated());
    }

    @Test
    @DisplayName("content_filter 与 insufficient_system_resource 原样记录")
    void testOpenAiAbnormalFinish() throws Exception {
        feed("{\"choices\":[{\"delta\":{\"content\":\"\"},\"finish_reason\":\"content_filter\"}]}");
        assertEquals("content_filter", handler.getFinishReason());
        feed("{\"choices\":[{\"delta\":{},\"finish_reason\":\"insufficient_system_resource\"}]}");
        assertEquals("insufficient_system_resource", handler.getFinishReason());
    }

    @Test
    @DisplayName("流没有给出 finish_reason 时为 null")
    void testNoFinishReason() throws Exception {
        feed("{\"choices\":[{\"delta\":{\"content\":\"正文\"}}]}");
        assertNull(handler.getFinishReason());
        assertFalse(handler.isTruncated());
    }

    // ======================== Anthropic Messages ========================

    @Test
    @DisplayName("Anthropic stop_reason=max_tokens 映射为 length")
    void testAnthropicMaxTokens() throws Exception {
        feed("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"思考\"}}");
        feed("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},\"usage\":{\"output_tokens\":30}}");
        feed("{\"type\":\"message_stop\"}");
        assertTrue(handler.isTruncated());
    }

    @Test
    @DisplayName("Anthropic 正常结束 / 工具调用 / 拒答统一成 OpenAI 叫法")
    void testAnthropicOtherStopReasons() throws Exception {
        // end_turn 是 Anthropic 每次正常回复的结束原因：上层只认 stop，原样透出会每轮刷 WARN
        feed("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}");
        assertEquals("stop", handler.getFinishReason());
        feed("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"stop_sequence\"}}");
        assertEquals("stop", handler.getFinishReason());
        feed("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}");
        assertEquals("tool_calls", handler.getFinishReason());
        feed("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"}}");
        assertEquals("content_filter", handler.getFinishReason());
        assertFalse(handler.isTruncated());
    }

    @Test
    @DisplayName("Anthropic 协议完整流结束后原因落在上层认得的取值里")
    void testAnthropicFullStreamReasonsAreKnownToCli() throws Exception {
        // CLIManager.handleStreamFinishReason 显式处理的取值；其余都会按"未预期的结束原因"记 WARN
        java.util.Set<String> known = new java.util.HashSet<>(
                java.util.Arrays.asList("stop", "length", "tool_calls", "content_filter", "insufficient_system_resource"));
        String[][] streams = {
                {"end_turn", "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n"},
                {"tool_use", "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n"},
                {"max_tokens", "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n"},
                {"refusal", "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"refusal\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n"},
        };
        for (String[] c : streams) {
            setUp();
            runStream(c[1]);
            assertTrue(known.contains(handler.getFinishReason()), c[0] + " → " + handler.getFinishReason());
        }
    }

    // ======================== OpenAI Responses ========================

    @Test
    @DisplayName("Responses response.completed → stop，response.incomplete(max_output_tokens) → length")
    void testResponsesTerminalEvents() throws Exception {
        feed("{\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":5,\"output_tokens\":5}}}");
        assertEquals("stop", handler.getFinishReason());

        feed("{\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}");
        assertTrue(handler.isTruncated());

        feed("{\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"content_filter\"}}}");
        assertEquals("content_filter", handler.getFinishReason());
    }

    // ======================== 跨请求状态 ========================

    @Test
    @DisplayName("结束原因不跨请求残留：新一轮流开始时清空")
    void testResetBetweenStreams() throws Exception {
        runStream("data: {\"choices\":[{\"delta\":{\"content\":\"半截\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}\n\n"
                + "data: [DONE]\n\n");
        assertTrue(handler.isTruncated());

        runStream("data: {\"choices\":[{\"delta\":{\"content\":\"下一轮\"}}]}\n\ndata: [DONE]\n\n");
        assertNull(handler.getFinishReason());
        assertFalse(handler.isTruncated());
    }
}
