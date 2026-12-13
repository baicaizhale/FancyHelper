package org.YanPl.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.YanPl.model.AIResponse;
import org.YanPl.model.NativeToolCall;

import java.util.ArrayList;
import java.util.List;

/**
 * AI API 响应解析器
 * 负责解析多种 API 格式的响应（OpenAI 兼容格式、CloudFlare 原生格式等）
 */
public class ResponseParser {

    /**
     * 解析 AI API 响应
     * 支持多种格式：OpenAI choices 格式、CloudFlare output 格式、CloudFlare result 格式
     *
     * @param responseJson 响应 JSON 对象
     * @return 解析后的 AIResponse，如果解析失败返回 null
     */
    public AIResponse parseResponse(JsonObject responseJson) {
        String textContent = null;
        String thoughtContent = null;
        List<NativeToolCall> toolCalls = null;
        long promptTokens = 0;
        long completionTokens = 0;

        // 解析 Token 使用情况 (OpenAI 格式)
        if (responseJson.has("usage") && responseJson.get("usage").isJsonObject()) {
            JsonObject usage = responseJson.getAsJsonObject("usage");
            promptTokens = usage.has("prompt_tokens") ? usage.get("prompt_tokens").getAsLong() : 0;
            completionTokens = usage.has("completion_tokens") ? usage.get("completion_tokens").getAsLong() : 0;
            // Responses API / Anthropic 的 usage 字段名不同（input_tokens / output_tokens）
            if (promptTokens == 0 && usage.has("input_tokens")) {
                promptTokens = usage.get("input_tokens").getAsLong();
            }
            if (completionTokens == 0 && usage.has("output_tokens")) {
                completionTokens = usage.get("output_tokens").getAsLong();
            }
        }
        // 解析 Token 使用情况 (CloudFlare result.usage 格式)
        else if (responseJson.has("result") && responseJson.get("result").isJsonObject()) {
            JsonObject result = responseJson.getAsJsonObject("result");
            if (result.has("usage") && result.get("usage").isJsonObject()) {
                JsonObject usage = result.getAsJsonObject("usage");
                promptTokens = usage.has("prompt_tokens") ? usage.get("prompt_tokens").getAsLong() : 0;
                completionTokens = usage.has("completion_tokens") ? usage.get("completion_tokens").getAsLong() : 0;
            }
        }

        // 1. 尝试解析 OpenAI 兼容格式 (choices 数组)
        ParsedContent openAiContent = parseOpenAiFormat(responseJson);
        if (openAiContent != null) {
            textContent = openAiContent.text;
            thoughtContent = openAiContent.thought;
            if (openAiContent.toolCalls != null) {
                toolCalls = openAiContent.toolCalls;
            }
        }

        // 2. 尝试解析 Cloudflare 原生 output 格式
        ParsedContent cfOutputContent = parseCloudFlareOutputFormat(responseJson);
        if (cfOutputContent != null) {
            if (textContent == null) textContent = cfOutputContent.text;
            if (thoughtContent == null) thoughtContent = cfOutputContent.thought;
            if (toolCalls == null && cfOutputContent.toolCalls != null) {
                toolCalls = cfOutputContent.toolCalls;
            }
        }

        // 3. 尝试解析 Cloudflare 原生 result 格式
        ParsedContent cfResultContent = parseCloudFlareResultFormat(responseJson);
        if (cfResultContent != null) {
            if (textContent == null) textContent = cfResultContent.text;
            if (thoughtContent == null) thoughtContent = cfResultContent.thought;
            if (toolCalls == null && cfResultContent.toolCalls != null) {
                toolCalls = cfResultContent.toolCalls;
            }
        }

        // 4. 尝试解析 Anthropic Messages 格式（content 块数组 + 顶层 stop_reason）
        ParsedContent anthropicContent = parseAnthropicFormat(responseJson);
        if (anthropicContent != null) {
            if (textContent == null) textContent = anthropicContent.text;
            if (thoughtContent == null) thoughtContent = anthropicContent.thought;
            if (toolCalls == null && anthropicContent.toolCalls != null) {
                toolCalls = anthropicContent.toolCalls;
            }
        }

        // 检查 finish_reason 字段
        String finishReason = extractFinishReason(responseJson);
        boolean isTruncated = "length".equals(finishReason);

        // 处理 finish_reason 为 stop 但 content 为空的情况（可能是模型错误或内容过滤）
        if ("stop".equals(finishReason) && textContent == null) {
            // API 返回了 stop 但没有内容，返回空字符串而不是 null
            return new AIResponse("", thoughtContent, promptTokens, completionTokens, false, toolCalls);
        }

        if (isTruncated && textContent == null) {
            // 当 finish_reason 为 length 且 content 为 null 时，返回空内容但标记为截断
            return new AIResponse("", thoughtContent, promptTokens, completionTokens, true, toolCalls);
        } else if (isTruncated && textContent != null) {
            // 当 finish_reason 为 length 但有内容时，标记为截断
            return new AIResponse(textContent, thoughtContent, promptTokens, completionTokens, true, toolCalls);
        }

        if (textContent != null) {
            return new AIResponse(textContent, thoughtContent, promptTokens, completionTokens, false, toolCalls);
        }
        // 只有原生函数调用、无正文内容（纯工具调用响应）也返回非 null，携带 toolCalls
        if (toolCalls != null && !toolCalls.isEmpty()) {
            return new AIResponse("", thoughtContent, promptTokens, completionTokens, false, toolCalls);
        }
        return null;
    }

    /**
     * 把 Anthropic 的 stop_reason 统一成 OpenAI 的 finish_reason 叫法：
     * end_turn / stop_sequence / pause_turn → stop，tool_use → tool_calls，
     * max_tokens → length，refusal → content_filter；未知值原样返回。
     *
     * 上层（CLIManager）只按 OpenAI 叫法判断：end_turn 原样透出会被当成"未预期的结束原因"
     * 每轮刷一条 WARN（DeepSeek Anthropic 兼容端点实测每次正常回复都以 end_turn 结束）。
     */
    public static String normalizeAnthropicStopReason(String stopReason) {
        if (stopReason == null) {
            return null;
        }
        switch (stopReason) {
            case "end_turn":
            case "stop_sequence":
            case "pause_turn":
                return "stop";
            case "tool_use":
                return "tool_calls";
            case "max_tokens":
                return "length";
            case "refusal":
                return "content_filter";
            default:
                return stopReason;
        }
    }

    /**
     * 提取 finish_reason 字段
     */
    private String extractFinishReason(JsonObject responseJson) {
        // 尝试 OpenAI 格式
        if (responseJson.has("choices") && responseJson.get("choices").isJsonArray()) {
            JsonArray choices = responseJson.getAsJsonArray("choices");
            if (choices.size() > 0) {
                JsonObject choice = choices.get(0).getAsJsonObject();
                if (choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()) {
                    return choice.get("finish_reason").getAsString();
                }
            }
        }
        // Anthropic：顶层 stop_reason，统一成 OpenAI 的 finish_reason 叫法
        if (responseJson.has("stop_reason") && !responseJson.get("stop_reason").isJsonNull()) {
            return normalizeAnthropicStopReason(responseJson.get("stop_reason").getAsString());
        }
        // OpenAI Responses：status=incomplete + incomplete_details.reason=max_output_tokens 表示截断
        if (responseJson.has("status") && !responseJson.get("status").isJsonNull()
                && "incomplete".equals(responseJson.get("status").getAsString())) {
            if (responseJson.has("incomplete_details") && responseJson.get("incomplete_details").isJsonObject()) {
                JsonObject details = responseJson.getAsJsonObject("incomplete_details");
                if (details.has("reason") && !details.get("reason").isJsonNull()
                        && "max_output_tokens".equals(details.get("reason").getAsString())) {
                    return "length";
                }
            }
            return "incomplete";
        }
        return null;
    }

    /**
     * 解析 OpenAI 兼容格式 (choices 数组)
     */
    private ParsedContent parseOpenAiFormat(JsonObject responseJson) {
        if (!responseJson.has("choices") || !responseJson.get("choices").isJsonArray()) {
            return null;
        }

        JsonArray choices = responseJson.getAsJsonArray("choices");
        if (choices.size() == 0) {
            return null;
        }

        JsonObject choice = choices.get(0).getAsJsonObject();
        if (!choice.has("message")) {
            return null;
        }

        JsonObject message = choice.getAsJsonObject("message");
        ParsedContent content = new ParsedContent();

        if (message.has("content") && !message.get("content").isJsonNull()) {
            content.text = message.get("content").getAsString();
        }

        // 处理 reasoning_content 字段（OpenAI 格式）
        if (message.has("reasoning_content") && !message.get("reasoning_content").isJsonNull()) {
            content.thought = message.get("reasoning_content").getAsString();
            // 如果 content 为空，将 reasoning_content 作为 content 兜底（真·工具调用兜底）；
            // 仅当 reasoning 疑似"思考循环"（尾部同一片段重复）时不顶替，保持 content 为空，
            // 让上层走自动重试/明确提示，避免把循环思考内容直接发给玩家。
            if ((content.text == null || content.text.isEmpty())
                    && content.thought != null
                    && ReasoningLoopDetector.detect(content.thought) == null) {
                content.text = content.thought;
            }
        }

        // 处理 reasoning 字段（Kimi K2.5 等模型格式）
        if (message.has("reasoning") && !message.get("reasoning").isJsonNull()) {
            String reasoning = message.get("reasoning").getAsString();
            // 如果 content 为空，将 reasoning 作为 content（包含思考过程和工具调用）；
            // 同样仅当 reasoning 非"思考循环"（无重复尾部）时才顶替。
            if ((content.text == null || content.text.isEmpty())
                    && reasoning != null
                    && ReasoningLoopDetector.detect(reasoning) == null) {
                content.text = reasoning;
            } else if (content.text != null && !content.text.isEmpty()) {
                // content 已有实际内容，reasoning 是真正的思考过程
                if (content.thought == null) {
                    content.thought = reasoning;
                }
            }
        }

        // 解析原生函数调用（OpenAI 格式 message.tool_calls）
        if (message.has("tool_calls") && message.get("tool_calls").isJsonArray()) {
            JsonArray toolCalls = message.getAsJsonArray("tool_calls");
            List<NativeToolCall> calls = new ArrayList<>();
            for (int i = 0; i < toolCalls.size(); i++) {
                JsonElement el = toolCalls.get(i);
                if (!el.isJsonObject()) continue;
                JsonObject tc = el.getAsJsonObject();
                String id = tc.has("id") && !tc.get("id").isJsonNull() ? tc.get("id").getAsString() : null;
                if (!tc.has("function") || !tc.get("function").isJsonObject()) continue;
                JsonObject fn = tc.getAsJsonObject("function");
                String name = fn.has("name") && !fn.get("name").isJsonNull() ? fn.get("name").getAsString() : null;
                String args = fn.has("arguments") && !fn.get("arguments").isJsonNull() ? fn.get("arguments").getAsString() : null;
                if (name != null) {
                    calls.add(new NativeToolCall(id, name, args == null ? "" : args));
                }
            }
            if (!calls.isEmpty()) {
                content.toolCalls = calls;
            }
        }

        return content;
    }

    /**
     * 解析 Anthropic Messages 格式。
     * 判定特征：顶层 content 为块数组（每块带 type），配合 type:"message" 或顶层 stop_reason。
     * 块类型：text→正文、thinking→思考、tool_use→原生函数调用。
     */
    private ParsedContent parseAnthropicFormat(JsonObject responseJson) {
        if (!responseJson.has("content") || !responseJson.get("content").isJsonArray()) {
            return null;
        }
        boolean isAnthropicShape = (responseJson.has("type") && !responseJson.get("type").isJsonNull()
                && "message".equals(responseJson.get("type").getAsString()))
                || responseJson.has("stop_reason");
        if (!isAnthropicShape) {
            return null;
        }

        JsonArray contentBlocks = responseJson.getAsJsonArray("content");
        ParsedContent content = new ParsedContent();
        for (int i = 0; i < contentBlocks.size(); i++) {
            JsonElement el = contentBlocks.get(i);
            if (!el.isJsonObject()) continue;
            JsonObject block = el.getAsJsonObject();
            String blockType = block.has("type") && !block.get("type").isJsonNull()
                    ? block.get("type").getAsString() : "";

            if ("text".equals(blockType)) {
                if (block.has("text") && !block.get("text").isJsonNull() && content.text == null) {
                    content.text = block.get("text").getAsString();
                }
            } else if ("thinking".equals(blockType)) {
                if (block.has("thinking") && !block.get("thinking").isJsonNull() && content.thought == null) {
                    content.thought = block.get("thinking").getAsString();
                }
            } else if ("tool_use".equals(blockType)) {
                String name = block.has("name") && !block.get("name").isJsonNull()
                        ? block.get("name").getAsString() : null;
                if (name != null) {
                    String callId = block.has("id") && !block.get("id").isJsonNull()
                            ? block.get("id").getAsString() : null;
                    // Anthropic 的工具参数是 input 对象，桥接层吃 JSON 字符串，这里序列化
                    String argsJson = block.has("input") && block.get("input").isJsonObject()
                            ? block.getAsJsonObject("input").toString() : "";
                    if (content.toolCalls == null) {
                        content.toolCalls = new ArrayList<>();
                    }
                    content.toolCalls.add(new NativeToolCall(callId, name, argsJson));
                }
            }
        }
        return content;
    }

    /**
     * 解析 Cloudflare 原生 output 格式
     */
    private ParsedContent parseCloudFlareOutputFormat(JsonObject responseJson) {
        if (!responseJson.has("output") || !responseJson.get("output").isJsonArray()) {
            return null;
        }

        JsonArray outputArray = responseJson.getAsJsonArray("output");
        ParsedContent content = new ParsedContent();

        for (int i = 0; i < outputArray.size(); i++) {
            JsonObject item = outputArray.get(i).getAsJsonObject();
            String itemType = item.has("type") ? item.get("type").getAsString() : "";

            if ("message".equals(itemType)) {
                parseMessageItem(item, content);
            } else if ("reasoning".equals(itemType)) {
                parseReasoningItem(item, content);
            } else if ("function_call".equals(itemType)) {
                // OpenAI Responses 官方形态：function_call 是顶层 output 项（CF gpt-oss 的嵌在 message.content 里）
                String name = item.has("name") && !item.get("name").isJsonNull()
                        ? item.get("name").getAsString() : null;
                if (name != null) {
                    String callId = item.has("call_id") && !item.get("call_id").isJsonNull()
                            ? item.get("call_id").getAsString() : null;
                    String args = item.has("arguments") && !item.get("arguments").isJsonNull()
                            ? item.get("arguments").getAsString() : "";
                    if (content.toolCalls == null) {
                        content.toolCalls = new ArrayList<>();
                    }
                    content.toolCalls.add(new NativeToolCall(callId, name, args));
                }
            }
        }

        return content;
    }

    /**
     * 解析 message 类型的 output 项
     */
    private void parseMessageItem(JsonObject item, ParsedContent content) {
        if (!item.has("content") || !item.get("content").isJsonArray()) {
            return;
        }

        JsonArray contents = item.getAsJsonArray("content");
        for (int j = 0; j < contents.size(); j++) {
            JsonObject contentObj = contents.get(j).getAsJsonObject();
            String type = contentObj.has("type") ? contentObj.get("type").getAsString() : "";

            if ("output_text".equals(type) && content.text == null) {
                if (!contentObj.get("text").isJsonNull()) {
                    content.text = contentObj.get("text").getAsString();
                }
            } else if (("thought".equals(type) || "reasoning".equals(type)) && content.thought == null) {
                if (!contentObj.get("text").isJsonNull()) {
                    content.thought = contentObj.get("text").getAsString();
                }
            } else if ("function_call".equals(type)) {
                // Cloudflare Responses API 的原生函数调用项
                String name = contentObj.has("name") && !contentObj.get("name").isJsonNull()
                        ? contentObj.get("name").getAsString() : null;
                String args = contentObj.has("arguments") && !contentObj.get("arguments").isJsonNull()
                        ? contentObj.get("arguments").getAsString() : null;
                String callId = contentObj.has("call_id") && !contentObj.get("call_id").isJsonNull()
                        ? contentObj.get("call_id").getAsString() : null;
                if (name != null) {
                    if (content.toolCalls == null) {
                        content.toolCalls = new ArrayList<>();
                    }
                    content.toolCalls.add(new NativeToolCall(callId, name, args == null ? "" : args));
                }
            }
        }
    }

    /**
     * 解析 reasoning 类型的 output 项
     */
    private void parseReasoningItem(JsonObject item, ParsedContent content) {
        if (content.thought != null) {
            return; // 已经有思考内容了，跳过
        }

        // 尝试从 summary 字段解析
        if (item.has("summary")) {
            content.thought = parseSummaryField(item.get("summary"), item);
        }

        // 如果 summary 没有内容，尝试从 content 字段解析
        if (content.thought == null && item.has("content") && item.get("content").isJsonArray()) {
            content.thought = parseReasoningContent(item.getAsJsonArray("content"));
        }
    }

    /**
     * 解析 summary 字段（可能是数组或字符串）
     */
    private String parseSummaryField(JsonElement summaryElement, JsonObject item) {
        if (summaryElement.isJsonArray()) {
            JsonArray summaryArray = summaryElement.getAsJsonArray();
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < summaryArray.size(); j++) {
                JsonObject summaryObj = summaryArray.get(j).getAsJsonObject();
                if (summaryObj.has("text") && !summaryObj.get("text").isJsonNull()) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(summaryObj.get("text").getAsString());
                }
            }
            return sb.length() > 0 ? sb.toString() : null;
        } else if (summaryElement.isJsonPrimitive()) {
            return summaryElement.getAsString();
        }
        return null;
    }

    /**
     * 解析 reasoning content 数组
     */
    private String parseReasoningContent(JsonArray contents) {
        StringBuilder sb = new StringBuilder();
        for (int j = 0; j < contents.size(); j++) {
            JsonObject contentObj = contents.get(j).getAsJsonObject();
            String type = contentObj.has("type") ? contentObj.get("type").getAsString() : "";
            if ("reasoning_text".equals(type) && contentObj.has("text") && !contentObj.get("text").isJsonNull()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(contentObj.get("text").getAsString());
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    /**
     * 解析 Cloudflare 原生 result 格式
     */
    private ParsedContent parseCloudFlareResultFormat(JsonObject responseJson) {
        if (!responseJson.has("result")) {
            return null;
        }

        JsonObject result = responseJson.getAsJsonObject("result");
        ParsedContent content = new ParsedContent();

        // 解析文本内容
        if (result.has("response") && !result.get("response").isJsonNull()) {
            content.text = result.get("response").getAsString();
        } else if (result.has("text") && !result.get("text").isJsonNull()) {
            content.text = result.get("text").getAsString();
        }

        // 解析思考内容
        if (result.has("reasoning") && !result.get("reasoning").isJsonNull()) {
            content.thought = result.get("reasoning").getAsString();
        } else if (result.has("thought") && !result.get("thought").isJsonNull()) {
            content.thought = result.get("thought").getAsString();
        }

        return content;
    }

    /**
     * 解析内容的内部类
     */
    private static class ParsedContent {
        String text;
        String thought;
        List<NativeToolCall> toolCalls;
    }
}
