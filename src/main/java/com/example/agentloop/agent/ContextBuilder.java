package com.example.agentloop.agent;

import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.model.ToolCall;
import com.example.agentloop.repository.MessageRepository;
import com.example.agentloop.session.Session;
import com.example.agentloop.tool.ToolRegistry;
import com.example.agentloop.tool.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public final class ContextBuilder {
    private static final int RECENT_TURNS = 10;
    private final MessageRepository messages;
    private final ToolRegistry tools;
    private final ObjectMapper mapper;

    public ContextBuilder(MessageRepository messages, ToolRegistry tools, ObjectMapper mapper) {
        this.messages = messages;
        this.tools = tools;
        this.mapper = mapper;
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

    public List<ChatMessage> toolEvents(ToolCall call, ToolResult result) {
        ObjectNode request = mapper.createObjectNode().put("type", "tool_call").put("tool_name", call.toolName());
        request.set("arguments", call.arguments());
        request.put("reasoning_summary", call.reasoningSummary());
        ObjectNode response = mapper.createObjectNode().put("type", "tool_result").put("tool_name", call.toolName());
        response.set("result", mapper.valueToTree(result));
        return List.of(new ChatMessage("assistant", request.toString()), new ChatMessage("tool", response.toString()));
    }
}
