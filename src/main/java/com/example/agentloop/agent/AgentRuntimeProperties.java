package com.example.agentloop.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("agent.runtime")
public record AgentRuntimeProperties(int maxToolCalls, int maxSteps) {
    public AgentRuntimeProperties {
        if (maxToolCalls < 0) {
            throw new IllegalArgumentException("agent.runtime.max-tool-calls 不能小于零");
        }
        if (maxSteps < 1) {
            throw new IllegalArgumentException("agent.runtime.max-steps 必须大于零");
        }
    }
}
