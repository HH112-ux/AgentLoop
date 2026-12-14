package com.example.agentloop.llm;

import com.example.agentloop.model.ChatMessage;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

public final class FakeLlmClient implements LlmClient {
    private final List<String> responses;
    private final List<List<ChatMessage>> snapshots = new ArrayList<>();

    public FakeLlmClient(String... responses) {
        this.responses = List.of(responses);
    }

    @Override
    public synchronized String chat(List<ChatMessage> messages) {
        int index = snapshots.size();
        snapshots.add(snapshot(messages));
        if (index >= responses.size()) {
            throw new IllegalStateException("FakeLlmClient 脚本已耗尽，第 " + (index + 1) + " 次调用缺少响应");
        }
        return responses.get(index);
    }

    public synchronized List<List<ChatMessage>> snapshots() {
        return snapshots.stream().map(FakeLlmClient::snapshot).toList();
    }

    private static List<ChatMessage> snapshot(List<ChatMessage> messages) {
        return messages.stream().map(message -> {
            JsonNode metadata = message.metadata();
            return new ChatMessage(message.role(), message.content(), metadata == null ? null : metadata.deepCopy());
        }).toList();
    }
}
