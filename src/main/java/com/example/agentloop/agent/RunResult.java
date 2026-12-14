package com.example.agentloop.agent;

/** 收到的工具请求包括超限请求，受理的请求包括校验失败，执行次数只统计进入工具函数的请求。 */
public record RunResult(String runId, String answer, String errorCode, int receivedToolRequests,
                        int acceptedToolRequests, int toolExecutions, int formatRepairs) {
}
