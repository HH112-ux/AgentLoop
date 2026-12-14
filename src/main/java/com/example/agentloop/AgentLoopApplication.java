package com.example.agentloop;

import com.example.agentloop.agent.AgentRuntimeProperties;
import com.example.agentloop.llm.OllamaProperties;
import com.example.agentloop.memory.MemoryProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({AgentRuntimeProperties.class, MemoryProperties.class, OllamaProperties.class})
public class AgentLoopApplication {
    public static void main(String[] args) {
        SpringApplication.run(AgentLoopApplication.class, args);
    }
}
