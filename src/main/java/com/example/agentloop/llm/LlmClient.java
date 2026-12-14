package com.example.agentloop.llm;

import com.example.agentloop.model.ChatMessage;

import java.util.List;

@FunctionalInterface
public interface LlmClient {
    String chat(List<ChatMessage> messages);
}
