package com.example.agentloop.repository;

import com.example.agentloop.agent.ExecutionContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class TraceRepository {
    private final JdbcTemplate jdbc;

    public TraceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 一个步骤对应一次模型输出，只有最后一步有 endReason。 */
    public record Step(int number, String parseStatus, String errorPath, String endReason) {
    }

    public void insert(ExecutionContext context, Step step) {
        jdbc.update("""
                INSERT INTO traces (user_id, session_id, run_id, step_number, parse_status, error_path, end_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, context.userId(), context.sessionId(), context.runId(), step.number(),
                step.parseStatus(), step.errorPath(), step.endReason());
    }

    public List<Step> findByRun(String userId, String sessionId, String runId) {
        return jdbc.query("""
                SELECT step_number, parse_status, error_path, end_reason
                FROM traces
                WHERE user_id = ? AND session_id = ? AND run_id = ?
                ORDER BY step_number
                """, (rs, rowNum) -> new Step(rs.getInt("step_number"), rs.getString("parse_status"),
                rs.getString("error_path"), rs.getString("end_reason")), userId, sessionId, runId);
    }
}
