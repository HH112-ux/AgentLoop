package com.example.agentloop.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("agent.runtime")
public record AgentRuntimeProperties(int maxToolCalls) {
    public AgentRuntimeProperties {
        if (maxToolCalls < 0) {
            throw new IllegalArgumentException("agent.runtime.max-tool-calls 不能小于零");
        }
    }
}
