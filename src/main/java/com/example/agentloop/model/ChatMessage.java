package com.example.agentloop.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

public record ChatMessage(String role, String content, JsonNode metadata) {
    public ChatMessage(String role, String content) {
        this(role, content, null);
    }

    /** 按消息正文估算输入，包括工具 JSON 和提示词。 */
    public static long contentCodePoints(List<ChatMessage> messages) {
        return messages.stream().map(ChatMessage::content)
                .mapToLong(text -> text.codePointCount(0, text.length())).sum();
    }
}
