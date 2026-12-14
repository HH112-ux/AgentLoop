package com.example.agentloop.agent;

/** 成功时返回 answer，失败时返回 errorCode，两者都可用 runId 查询轨迹。 */
public record RunResult(String runId, String answer, String errorCode) {
}
