package com.example.agentloop.session;

/** summaryThroughMessageId 为摘要覆盖的最后一条答复 ID，0 表示尚未生成摘要。 */
public record Session(String userId, String sessionId, String summary, long summaryThroughMessageId) {
}
