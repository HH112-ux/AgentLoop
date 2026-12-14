package com.example.agentloop.tool;

import com.fasterxml.jackson.databind.JsonNode;

/** 成功时 data 为工具数据，超出长度上限时改为文本预览并标记 truncated。 */
public record ToolResult(String status, JsonNode data, String errorCode, String error, boolean truncated) {
    public ToolResult {
        data = data == null ? null : data.deepCopy();
    }

    @Override
    public JsonNode data() {
        return data == null ? null : data.deepCopy();
    }

    public static ToolResult success(JsonNode data) {
        return new ToolResult("success", data, null, null, false);
    }

    public static ToolResult failure(String errorCode, String error) {
        return new ToolResult("error", null, errorCode, error, false);
    }
}
