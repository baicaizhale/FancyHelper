package org.YanPl.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Search API 对 query 的硬约束：1～128 个 Unicode 字符、不能全为空白，违反即 400
 * （DeepSeek 真实接口实测 "'query' must be at most 128 characters"）。
 */
@DisplayName("DeepSeekSearchAPI 搜索词归一化测试")
class DeepSeekSearchAPIQueryTest {

    @Test
    @DisplayName("普通搜索词原样保留（仅去首尾空白）")
    void testPlainQuery() {
        assertEquals("Minecraft Paper 1.21.4", DeepSeekSearchAPI.normalizeQuery("  Minecraft Paper 1.21.4 \n"));
        assertEquals("DeepSeek 模型 发布", DeepSeekSearchAPI.normalizeQuery("DeepSeek 模型 发布"));
    }

    @Test
    @DisplayName("超长搜索词截到 128 个字符，而不是原样发出吃 400")
    void testOverlongQueryTruncated() {
        String longQuery = "Minecraft " + " ".repeat(0) + "x".repeat(300);
        String normalized = DeepSeekSearchAPI.normalizeQuery(longQuery);
        assertNotNull(normalized);
        assertEquals(128, normalized.codePointCount(0, normalized.length()));
    }

    @Test
    @DisplayName("中文与 emoji 按字符数计，不把代理对切成两半")
    void testTruncationByCodePoints() {
        String emoji = "\uD83D\uDE00"; // 单个码点、两个 char
        String query = emoji.repeat(200);
        String normalized = DeepSeekSearchAPI.normalizeQuery(query);
        assertNotNull(normalized);
        assertEquals(128, normalized.codePointCount(0, normalized.length()));
        assertTrue(normalized.chars().allMatch(c -> c == 0xD83D || c == 0xDE00));
        assertEquals(0xD83D, normalized.charAt(normalized.length() - 2));
        assertEquals(0xDE00, normalized.charAt(normalized.length() - 1));

        String chinese = "帮".repeat(129);
        assertEquals(128, DeepSeekSearchAPI.normalizeQuery(chinese).codePointCount(0, 128));
    }

    @Test
    @DisplayName("恰好 128 个字符不截断")
    void testExactLimitKept() {
        String exact = "a".repeat(DeepSeekSearchAPI.MAX_QUERY_CHARS);
        assertSame(exact, DeepSeekSearchAPI.normalizeQuery(exact));
    }

    @Test
    @DisplayName("空串、全空白、null 判定为无效搜索词")
    void testInvalidQuery() {
        assertNull(DeepSeekSearchAPI.normalizeQuery(null));
        assertNull(DeepSeekSearchAPI.normalizeQuery(""));
        assertNull(DeepSeekSearchAPI.normalizeQuery("   \t\n "));
    }
}
