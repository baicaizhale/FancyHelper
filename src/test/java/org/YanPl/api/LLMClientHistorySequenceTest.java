package org.YanPl.api;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.YanPl.FancyHelper;
import org.YanPl.manager.ConfigManager;
import org.YanPl.model.DialogueSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * 出站消息序列的跨轮一致性。
 *
 * 合成 assistant 消息（进入 CLI 的问候语、Plan Mode 通知）没有思考链。旧逻辑在它恰好是
 * "最后一条 assistant" 时把它从请求里摘掉，导致新会话首轮是 [system, Continue, 用户消息]，
 * 第二轮起变成 [system, Continue, 欢迎语, 用户消息, ...]：两轮前缀不一致，第二轮只能命中
 * system 部分（DeepSeek 真实 API 实测丢 2 个缓存块）。现在每一轮都保留它。
 */
@DisplayName("LLMClient 出站消息序列一致性测试")
class LLMClientHistorySequenceTest {

    private LLMClient client;
    private ConfigManager configManager;
    private final Gson gson = new Gson();

    @BeforeEach
    void setUp() {
        FancyHelper plugin = Mockito.mock(FancyHelper.class);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("TestLogger"));
        configManager = Mockito.mock(ConfigManager.class);
        when(plugin.getConfigManager()).thenReturn(configManager);
        when(configManager.getApiTimeoutSeconds()).thenReturn(120);
        client = new LLMClient(plugin);
    }

    private JsonArray build(DialogueSession session, boolean includeReasoning) throws Exception {
        Method m = LLMClient.class.getDeclaredMethod("buildMessagesArray",
                org.bukkit.entity.Player.class, DialogueSession.class, java.util.List.class, boolean.class);
        m.setAccessible(true);
        return (JsonArray) m.invoke(client, null, session, Collections.singletonList("系统提示词"), includeReasoning);
    }

    /** 新会话首轮的历史形态：欢迎语（合成 assistant）+ 玩家第一句话。 */
    private DialogueSession firstTurnSession() {
        DialogueSession session = new DialogueSession();
        session.addMessage("assistant", "晚上好，欢迎回来");
        session.addMessage("user", "帮我记一下坐标");
        return session;
    }

    private static boolean has(JsonObject msg, String field) {
        return msg.has(field) && !msg.get(field).isJsonNull();
    }

    @Test
    @DisplayName("DeepSeek：首轮保留欢迎语并补空 reasoning_content 占位")
    void testDeepSeekKeepsGreetingWithPlaceholder() throws Exception {
        when(configManager.isDeepSeekAi()).thenReturn(true);
        JsonArray messages = build(firstTurnSession(), true);
        // system, Continue, greeting, user
        assertEquals(4, messages.size());
        assertEquals("user", messages.get(1).getAsJsonObject().get("role").getAsString());
        JsonObject greeting = messages.get(2).getAsJsonObject();
        assertEquals("assistant", greeting.get("role").getAsString());
        assertEquals("晚上好，欢迎回来", greeting.get("content").getAsString());
        assertTrue(has(greeting, "reasoning_content"), "合成 assistant 应带空 reasoning_content 占位");
        assertEquals("", greeting.get("reasoning_content").getAsString());
    }

    @Test
    @DisplayName("首轮请求是第二轮请求的前缀（缓存前缀不断）")
    void testFirstTurnIsPrefixOfSecondTurn() throws Exception {
        when(configManager.isDeepSeekAi()).thenReturn(true);

        JsonArray turn1 = build(firstTurnSession(), true);

        DialogueSession second = firstTurnSession();
        second.addMessage("assistant", "记好了", "思考链 r1");
        second.addMessage("user", "再复述一遍");
        JsonArray turn2 = build(second, true);

        assertEquals(turn1.size() + 2, turn2.size());
        for (int i = 0; i < turn1.size(); i++) {
            assertEquals(gson.toJson(turn1.get(i)), gson.toJson(turn2.get(i)),
                    "第 " + i + " 条消息在两轮间必须字节一致，否则前缀缓存失效");
        }
        JsonObject reply = turn2.get(turn1.size()).getAsJsonObject();
        assertEquals("思考链 r1", reply.get("reasoning_content").getAsString());
    }

    @Test
    @DisplayName("通用 OpenAI 兼容端点：无真实思考链时不凭空添加该字段，但欢迎语同样保留")
    void testGenericProviderNoPlaceholderWithoutReasoning() throws Exception {
        when(configManager.isDeepSeekAi()).thenReturn(false);
        JsonArray messages = build(firstTurnSession(), true);
        assertEquals(4, messages.size());
        JsonObject greeting = messages.get(2).getAsJsonObject();
        assertEquals("晚上好，欢迎回来", greeting.get("content").getAsString());
        assertFalse(has(greeting, "reasoning_content"));
    }

    @Test
    @DisplayName("通用 OpenAI 兼容端点：已有真实思考链时，合成 assistant 补空占位")
    void testGenericProviderPlaceholderWhenReasoningPresent() throws Exception {
        when(configManager.isDeepSeekAi()).thenReturn(false);
        DialogueSession session = firstTurnSession();
        session.addMessage("assistant", "记好了", "思考链 r1");
        session.addMessage("user", "再复述一遍");
        JsonArray messages = build(session, true);
        assertEquals("", messages.get(2).getAsJsonObject().get("reasoning_content").getAsString());
        assertEquals("思考链 r1", messages.get(4).getAsJsonObject().get("reasoning_content").getAsString());
    }

    @Test
    @DisplayName("不回传思考链的路径（CloudFlare 等）消息形态不变")
    void testNoReasoningPathUntouched() throws Exception {
        when(configManager.isDeepSeekAi()).thenReturn(false);
        JsonArray messages = build(firstTurnSession(), false);
        assertEquals(4, messages.size());
        assertFalse(has(messages.get(2).getAsJsonObject(), "reasoning_content"));
    }
}
