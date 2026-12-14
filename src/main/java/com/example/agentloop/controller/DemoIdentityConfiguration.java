package com.example.agentloop.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;
import org.springframework.util.Assert;

@Configuration(proxyBeanMethods = false)
public class DemoIdentityConfiguration {
    @Bean
    @Fallback
    CurrentUserProvider demoCurrentUserProvider(@Value("${agent.demo-user-id}") String userId) {
        Assert.hasText(userId, "agent.demo-user-id 不能为空");
        return () -> userId;
    }
}
