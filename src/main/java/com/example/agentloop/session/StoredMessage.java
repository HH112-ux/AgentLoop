package com.example.agentloop.session;

import com.example.agentloop.model.ChatMessage;

public record StoredMessage(long messageId, String runId, ChatMessage message) {
}
