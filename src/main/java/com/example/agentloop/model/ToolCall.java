package com.example.agentloop.model;

import com.fasterxml.jackson.databind.JsonNode;

public record ToolCall(String toolName, JsonNode arguments, String reasoningSummary) implements AgentOutput {
}
