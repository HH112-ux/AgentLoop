package com.example.agentloop.memory;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("agent.memory")
public record MemoryProperties(int contextBudgetCodePoints, int retainedTurns,
                               int maxSummaryRequestCodePoints, int maxSummaryCodePoints) {
    public MemoryProperties {
        if (contextBudgetCodePoints < 1 || retainedTurns < 0 || maxSummaryRequestCodePoints < 1
                || maxSummaryCodePoints < 1) {
            throw new IllegalArgumentException("agent.memory 码点预算须为正数，保留轮数须大于或等于零");
        }
    }
}
