package com.example.agentloop.agent;

import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.repository.MessageRepository;
import com.example.agentloop.session.Session;
import com.example.agentloop.tool.ToolRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public final class ContextBuilder {
    private static final int RECENT_TURNS = 10;
    private final MessageRepository messages;
    private final ToolRegistry tools;

    public ContextBuilder(MessageRepository messages, ToolRegistry tools) {
        this.messages = messages;
        this.tools = tools;
    }

    public List<ChatMessage> build(Session session, String input) {
        List<ChatMessage> request = new ArrayList<>();
        request.add(new ChatMessage("system", SystemPrompt.TEXT));
        request.add(new ChatMessage("system", "可用工具：" + tools.modelDefinitionsJson()));
        if (!session.summary().isBlank()) {
            request.add(new ChatMessage("system", "会话摘要：" + session.summary()));
        }
        request.addAll(messages.recentTurns(session, RECENT_TURNS));
        request.add(new ChatMessage("user", input));
        return request;
    }
}
