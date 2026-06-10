package com.example.longassets.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 LLM 响应中尽力提取 JSON 的小工具。
 * 兼容：纯 JSON / Markdown ```json 包裹 / 前后夹杂说明文字 / 多段混杂。
 */
@Slf4j
public final class JsonExtractor {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern CODE_FENCE = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);
    // MiniMax-M3 默认会把思考过程以 <think>...</think> 标签塞在 content 里
    private static final Pattern THINK_BLOCK = Pattern.compile("<think>[\\s\\S]*?(?:</think>|$)", Pattern.CASE_INSENSITIVE);

    private JsonExtractor() {}

    /** 剥离 MiniMax-M3 的 <think>...</think> 块；找不到则原样返回。 */
    public static String stripThinking(String text) {
        if (text == null) return "";
        return THINK_BLOCK.matcher(text).replaceAll("").trim();
    }

    /**
     * 提取第一个合法的 JSON 对象。
     * 策略：
     *   1) 优先 ```json``` 围栏
     *   2) 优先 stripThinking 后整段
     *   3) 否则从每个「{」位置起依次尝试解析，直到成功
     */
    public static String extractObject(String text) {
        return extract(text, '{', '}');
    }

    /** 提取第一个合法的 JSON 数组 */
    public static String extractArray(String text) {
        return extract(text, '[', ']');
    }

    private static String extract(String text, char open, char close) {
        if (text == null) return "";
        text = stripThinking(text);

        // 1) ```json``` 围栏
        Matcher fence = CODE_FENCE.matcher(text);
        if (fence.find()) {
            String body = fence.group(1).trim();
            if (tryParse(body) != null) return body;
        }

        // 2) 整段直接试一次
        String whole = text.trim();
        if (tryParse(whole) != null) return whole;

        // 3) 从每个 openChar 位置起逐个试
        for (int start = 0; (start = text.indexOf(open, start)) >= 0; start++) {
            int end = findBalancedEnd(text, start, open, close);
            if (end < 0) continue;
            String candidate = text.substring(start, end + 1);
            if (tryParse(candidate) != null) return candidate;
        }

        log.warn("[JSON EXTRACT] 找不到合法 JSON 段（open={}，close={}）", open, close);
        return ""; // 找不到，让 parseXxx 走兜底空 map
    }

    /**
     * 从 start 起找匹配的 close（考虑嵌套和字符串字面量）。
     * 找不到返回 -1。
     */
    private static int findBalancedEnd(String text, int start, char open, char close) {
        int depth = 0;
        boolean inStr = false;
        boolean escape = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escape) { escape = false; continue; }
            if (c == '\\' && inStr) { escape = true; continue; }
            if (c == '"') { inStr = !inStr; continue; }
            if (inStr) continue;
            if (c == open) depth++;
            else if (c == close) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /** 试解析一个字符串；合法返回原值，不合法返回 null */
    private static String tryParse(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            MAPPER.readValue(s, new TypeReference<Object>() {});
            return s;
        } catch (Exception ignore) {
            return null;
        }
    }

    public static Map<String, Object> parseObject(String text) {
        String body = extractObject(text);
        if (body.isEmpty()) {
            log.warn("[parseObject] 没有可解析的 JSON，原文 preview=\"{}\"",
                    text == null ? "" : text.substring(0, Math.min(200, text.length())));
            return Map.of();
        }
        try {
            return MAPPER.readValue(body, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("parseObject 失败: {}", e.getMessage());
            return Map.of();
        }
    }

    public static List<Map<String, Object>> parseArray(String text) {
        String body = extractArray(text);
        if (body.isEmpty()) {
            log.warn("[parseArray] 没有可解析的 JSON，原文 preview=\"{}\"",
                    text == null ? "" : text.substring(0, Math.min(200, text.length())));
            return List.of();
        }
        try {
            return MAPPER.readValue(body, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("parseArray 失败: {}", e.getMessage());
            return List.of();
        }
    }
}
