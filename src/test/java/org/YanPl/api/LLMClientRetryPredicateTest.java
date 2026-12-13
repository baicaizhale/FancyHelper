package org.YanPl.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 发送层重试判定：哪些链路错误值得重发。
 *
 * JDK 的 java.net.http 不会自动重放被对端关闭的连接，keep-alive 连接过期、TLS 握手被中途掐断
 * 都会直接以 IOException 抛给调用方；这些请求服务端并未完整处理，重发是安全的。
 */
@DisplayName("LLMClient 链路错误重试判定测试")
class LLMClientRetryPredicateTest {

    @Test
    @DisplayName("既有的三类偶发错误仍重试")
    void testExistingTransientErrors() {
        assertTrue(LLMClient.isTransientNetworkError("HTTP/1.1 header parser received no bytes"));
        assertTrue(LLMClient.isTransientNetworkError("Connection reset"));
        assertTrue(LLMClient.isTransientNetworkError("EOF reached while reading"));
    }

    @Test
    @DisplayName("TLS 握手被对端终止也重试（DeepSeek Anthropic 端点实测偶发）")
    void testHandshakeTerminatedIsTransient() {
        assertTrue(LLMClient.isTransientNetworkError("Remote host terminated the handshake"));
    }

    @Test
    @DisplayName("非链路错误与空消息不重试，避免重复计费或掩盖真正的故障")
    void testNonTransientErrors() {
        assertFalse(LLMClient.isTransientNetworkError(null));
        assertFalse(LLMClient.isTransientNetworkError("HTTP/1.1 header parser received 400"));
        assertFalse(LLMClient.isTransientNetworkError("Invalid HTTP request"));
        assertFalse(LLMClient.isTransientNetworkError("certificate subject does not match host"));
        assertFalse(LLMClient.isTransientNetworkError("request timed out"));
    }
}
