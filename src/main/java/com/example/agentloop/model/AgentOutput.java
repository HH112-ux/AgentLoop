package com.example.agentloop.model;

public sealed interface AgentOutput permits ToolCall, FinalAnswer {
    int MAX_SUMMARY_CODE_POINTS = 80;

    String reasoningSummary();
}
