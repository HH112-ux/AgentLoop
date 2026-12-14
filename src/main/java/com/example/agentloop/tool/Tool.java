package com.example.agentloop.tool;

import com.example.agentloop.agent.ExecutionContext;
import com.fasterxml.jackson.databind.JsonNode;

public interface Tool {
    String name();

    String description();

    JsonNode parametersSchema();

    ToolResult execute(JsonNode arguments, ExecutionContext context);
}
