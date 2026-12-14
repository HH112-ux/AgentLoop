package com.example.agentloop.repository;

import com.example.agentloop.agent.ExecutionContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MemoryCallRepository {
    private final JdbcTemplate jdbc;

    public MemoryCallRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(ExecutionContext context, long inputCodePoints, int summaryCodePoints,
                       Long coveredThroughMessageId, String errorCode) {
        jdbc.update("""
                INSERT INTO memory_calls (user_id, session_id, run_id, input_code_points, summary_code_points,
                                          covered_through_message_id, status, error_code)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, context.userId(), context.sessionId(), context.runId(), inputCodePoints, summaryCodePoints,
                coveredThroughMessageId, errorCode == null ? "success" : "error", errorCode);
    }
}
