package org.YanPl.api;

import org.YanPl.FancyHelper;
import org.YanPl.manager.ConfigManager;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * 两处由真实端点实测暴露的流式处理缺口：
 *
 * 1. Anthropic 的最终用量（含缓存命中数）在 message_delta 里，message_start 只是初始值；
 *    只读 message_start 会把命中缓存时的 prompt 总量算少、缓存统计也对不上。
 * 2. 上游在返回 200 之后以数据帧报错（Anthropic 的 error 事件、Responses 的 response.failed 等）：
 *    此前这类错误帧被静默丢弃，随后的 EOF 被当成正常结束，玩家拿到残缺或空白的回复。
 */
@DisplayName("StreamingHandler 流式用量与流中错误帧测试")
class StreamingHandlerStreamErrorTest {

    private StreamingHandler handler;
    private Handler warningSink;

    @BeforeEach
    void setUp() {
        FancyHelper plugin = Mockito.mock(FancyHelper.class);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("TestLogger"));
        Player player = Mockito.mock(Player.class);
        when(plugin.getConfigManager()).thenReturn(Mockito.mock(ConfigManager.class));
        when(plugin.getConfigManager().getApiTimeoutSeconds()).thenReturn(120);
        handler = new StreamingHandler(plugin, player);
    }

    @AfterEach
    void tearDown() {
        if (warningSink != null) {
            Logger.getLogger("TestLogger").removeHandler(warningSink);
            warningSink = null;
        }
    }

    private void feed(String json) throws Exception {
        Method m = StreamingHandler.class.getDeclaredMethod("extractTextFromSSE", String.class);
        m.setAccessible(true);
        m.invoke(handler, json);
    }

    private long field(String name) throws Exception {
        Field f = StreamingHandler.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.getLong(handler);
    }

    /** 用真实 SSE 字节流驱动 processStream，返回错误回调收到的异常（正常完成为 null）。 */
    private Throwable runStream(String sseBody) throws Exception {
        AtomicReference<String> completed = new AtomicReference<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        handler.setOnCompleteCallback(completed::set);
        handler.setOnErrorCallback(failed::set);
        @SuppressWarnings("unchecked")
        HttpResponse<InputStream> response = (HttpResponse<InputStream>) Mockito.mock(HttpResponse.class);
        when(response.body()).thenReturn(new ByteArrayInputStream(sseBody.getBytes(StandardCharsets.UTF_8)));
        try {
            handler.processStream(response);
        } catch (IOException expected) {
            // 与真实调用方一致：错误回调先行，异常随后抛给上层
        }
        assertNull(completed.get(), "失败或未测试完成的流不应触发完成回调");
        return failed.get();
    }

    private void assertCompletesNormally(String sseBody) throws Exception {
        AtomicReference<String> completed = new AtomicReference<>();
        handler.setOnCompleteCallback(completed::set);
        @SuppressWarnings("unchecked")
        HttpResponse<InputStream> response = (HttpResponse<InputStream>) Mockito.mock(HttpResponse.class);
        when(response.body()).thenReturn(new ByteArrayInputStream(sseBody.getBytes(StandardCharsets.UTF_8)));
        assertEquals("正文", handler.processStream(response));
        assertEquals("正文", completed.get());
    }

    // ======================== Anthropic 用量 ========================

    @Test
    @DisplayName("message_delta 的最终用量覆盖 message_start 的初始值（含缓存命中）")
    void testAnthropicFinalUsageFromMessageDelta() throws Exception {
        feed("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":186,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0,\"output_tokens\":0}}}");
        assertEquals(186L, field("pendingUsageInput"));

        feed("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{"
                + "\"input_tokens\":186,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":128,\"output_tokens\":171}}");
        assertEquals(314L, field("pendingUsageInput"), "总输入 = input + cache_creation + cache_read");
        assertEquals(128L, field("pendingUsageCacheHit"));
        assertEquals(186L, field("pendingUsageCacheMiss"));
        assertEquals(171L, field("pendingUsageOutput"));
    }

    @Test
    @DisplayName("上游不报缓存字段时不记命中统计，避免每轮刷一条 0%")
    void testAnthropicUsageWithoutCacheFields() throws Exception {
        feed("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":120,\"output_tokens\":1}}}");
        feed("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":40}}");
        assertEquals(120L, field("pendingUsageInput"));
        assertEquals(40L, field("pendingUsageOutput"));
        assertEquals(0L, field("pendingUsageCacheHit"));
        assertEquals(0L, field("pendingUsageCacheMiss"));
    }

    // ======================== 流中错误帧 ========================

    @Test
    @DisplayName("chat/completions 流中途的 {\"error\":...} 数据帧按失败处理，不再当正常完成")
    void testOpenAiCompatErrorFrame() throws Exception {
        Throwable error = runStream("data: {\"choices\":[{\"delta\":{\"content\":\"正文\"}}]}\n\n"
                + "data: {\"error\":{\"message\":\"backend exploded\",\"type\":\"server_error\",\"code\":\"internal_error\"}}\n\n");
        assertNotNull(error);
        assertTrue(error.getMessage().contains("backend exploded"), error.getMessage());
        assertTrue(error.getMessage().contains("server_error"), error.getMessage());
    }

    @Test
    @DisplayName("Anthropic 的 error 事件按失败处理")
    void testAnthropicErrorEvent() throws Exception {
        Throwable error = runStream("event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}\n\n"
                + "event: error\n"
                + "data: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n");
        assertNotNull(error);
        assertTrue(error.getMessage().contains("overloaded_error"), error.getMessage());
        assertTrue(error.getMessage().contains("Overloaded"), error.getMessage());
    }

    @Test
    @DisplayName("Responses 的 response.failed 按失败处理")
    void testResponsesFailedEvent() throws Exception {
        Throwable error = runStream("data: {\"type\":\"response.output_text.delta\",\"delta\":\"半截\"}\n\n"
                + "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"server_error\",\"message\":\"generation failed\"}}}\n\n");
        assertNotNull(error);
        assertTrue(error.getMessage().contains("response.failed"), error.getMessage());
        assertTrue(error.getMessage().contains("generation failed"), error.getMessage());
    }

    @Test
    @DisplayName("同一流里只保留第一条错误")
    void testFirstErrorWins() throws Exception {
        Throwable error = runStream("data: {\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"first\"}\n\n"
                + "data: {\"error\":{\"message\":\"second\"}}\n\n"
                + "data: {\"type\":\"response.failed\"}\n\n");
        assertNotNull(error);
        assertTrue(error.getMessage().contains("first"), error.getMessage());
        assertFalse(error.getMessage().contains("second"), error.getMessage());
        assertFalse(error.getMessage().contains("response.failed"), error.getMessage());
    }

    // ======================== 正常流不受影响 ========================

    @Test
    @DisplayName("三种协议的正常流照常完成")
    void testNormalStreamsStillComplete() throws Exception {
        assertCompletesNormally("data: {\"choices\":[{\"delta\":{\"content\":\"正文\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n");
        setUp();
        assertCompletesNormally("event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"正文\"}}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}\n\n"
                + "data: {\"type\":\"message_stop\"}\n\n");
        setUp();
        assertCompletesNormally("data: {\"type\":\"response.output_text.delta\",\"delta\":\"正文\"}\n\n"
                + "data: {\"type\":\"response.completed\",\"response\":{\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}}\n\n");
    }

    // ======================== SSE 的 event: 字段行（Anthropic 流） ========================

    /** 收集 TestLogger 的 WARN 及以上记录；测完由 tearDown 摘除。 */
    private List<String> attachWarningCollector() {
        List<String> warnings = new ArrayList<>();
        warningSink = new Handler() {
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
        Logger.getLogger("TestLogger").addHandler(warningSink);
        return warnings;
    }

    private String run(String sseBody) throws Exception {
        @SuppressWarnings("unchecked")
        HttpResponse<InputStream> response = (HttpResponse<InputStream>) Mockito.mock(HttpResponse.class);
        when(response.body()).thenReturn(new ByteArrayInputStream(sseBody.getBytes(StandardCharsets.UTF_8)));
        return handler.processStream(response);
    }

    @Test
    @DisplayName("Anthropic 纯工具调用流（每个数据块前带 event: 行、整条流无正文）不触发非SSE回退，也不刷 WARN")
    void testAnthropicEventLinesToolUseOnly() throws Exception {
        List<String> warnings = attachWarningCollector();
        String text = run("event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":120,\"output_tokens\":0}}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"The player wants\"}}\n\n"
                + "event: content_block_stop\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_1\",\"name\":\"run\",\"input\":{}}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"command\\\": \\\"time query daytime\\\"}\"}}\n\n"
                + "event: content_block_stop\n"
                + "data: {\"type\":\"content_block_stop\",\"index\":1}\n\n"
                + "event: message_delta\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"input_tokens\":138,\"cache_read_input_tokens\":3456,\"output_tokens\":40}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n\n");
        assertEquals("", text, "纯工具调用回复没有正文");
        assertEquals(1, handler.getNativeToolCalls().size(), "工具调用仍从 data: 行里解析出来");
        assertEquals("run", handler.getNativeToolCalls().get(0).name());
        assertEquals("{\"command\": \"time query daytime\"}", handler.getNativeToolCalls().get(0).argumentsJson());
        assertEquals("tool_calls", handler.getFinishReason());
        assertTrue(warnings.stream().noneMatch(w -> w.contains("[Stream]")), "不应出现流解析 WARN: " + warnings);
    }

    @Test
    @DisplayName("带 event: 行与正文的 Anthropic 流照常完成，event: 行不影响文本提取")
    void testAnthropicEventLinesWithText() throws Exception {
        List<String> warnings = attachWarningCollector();
        String text = run("event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":120,\"output_tokens\":0}}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"你好\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"，世界\"}}\n\n"
                + "event: message_delta\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n\n");
        assertEquals("你好，世界", text);
        assertEquals("stop", handler.getFinishReason());
        assertTrue(warnings.stream().noneMatch(w -> w.contains("[Stream]")), "不应出现流解析 WARN: " + warnings);
    }

    @Test
    @DisplayName("非SSE回退仍可用：没有 data: 前缀的裸 JSON 行照常被当作响应体解析，不被当作 SSE 字段行丢弃")
    void testNonSseFallbackStillWorks() throws Exception {
        // 回退解析只认分块/通用格式（见 extractTextFromSSE 注释），这里用 OpenAI 分块形态的裸 JSON 行
        String text = run("{\"choices\":[{\"delta\":{\"content\":\"整段回复\"}}]}");
        assertEquals("整段回复", text);
    }
}
