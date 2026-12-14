package com.example.agentloop.model;

import com.fasterxml.jackson.databind.JsonNode;

public record ChatMessage(String role, String content, JsonNode metadata) {
    public ChatMessage(String role, String content) {
        this(role, content, null);
    }
}
