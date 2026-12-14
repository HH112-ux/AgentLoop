package com.example.agentloop.repository;

import com.example.agentloop.agent.ExecutionContext;
import com.example.agentloop.model.ToolCall;
import com.example.agentloop.session.Session;
import com.example.agentloop.tool.ToolExecution;
import com.example.agentloop.tool.ToolResult;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Repository
public class TraceRepository {
    private static final String SELECT_STEPS = """
            SELECT run_id, step_number, parse_status, error_path, end_reason, reasoning_summary,
                   tool_name, arguments_json, result_json, function_entered, duration_ms
            FROM traces LEFT JOIN trace_details USING (user_id, session_id, run_id, step_number)
            WHERE user_id = :user AND session_id = :session
            """;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate queries;
    private final ObjectMapper mapper;
    private final ObjectReader reader;

    public TraceRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.queries = new NamedParameterJdbcTemplate(jdbc);
        this.mapper = mapper;
        this.reader = mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    /** 一次 chat 对应一步。超限时保留请求，只有受理的请求才有 execution。 */
    public record Step(int number, String parseStatus, String errorPath, String endReason,
                       String reasoningSummary, String toolName, JsonNode arguments, ToolExecution execution) {
        public Step(int number, String parseStatus, String errorPath, String endReason) {
            this(number, parseStatus, errorPath, endReason, null, null, null, null);
        }

        public static Step answer(int number, String summary) {
            return new Step(number, "ok", null, "final", summary, null, null, null);
        }

        public static Step tool(int number, ToolCall call, ToolExecution execution, String endReason) {
            return new Step(number, "ok", null, endReason, call.reasoningSummary(),
                    call.toolName(), call.arguments(), execution);
        }
    }

    @Transactional
    public void insert(ExecutionContext context, Step step) {
        jdbc.update("""
                INSERT INTO traces (user_id, session_id, run_id, step_number, parse_status, error_path, end_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, context.userId(), context.sessionId(), context.runId(), step.number(),
                step.parseStatus(), step.errorPath(), step.endReason());
        if (step.reasoningSummary() == null) {
            return;
        }
        ToolExecution execution = step.execution();
        jdbc.update("""
                INSERT INTO trace_details (user_id, session_id, run_id, step_number, reasoning_summary,
                                           tool_name, arguments_json, result_json, function_entered, duration_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, context.userId(), context.sessionId(), context.runId(), step.number(), step.reasoningSummary(),
                step.toolName(), step.arguments() == null ? null : step.arguments().toString(),
                execution == null ? null : mapper.valueToTree(execution.result()).toString(),
                execution == null ? null : execution.functionEntered(),
                execution == null ? null : execution.durationMillis());
    }

    public List<Step> findByRun(String userId, String sessionId, String runId) {
        return queries.query(SELECT_STEPS + "AND run_id = :run ORDER BY step_number",
                Map.of("user", userId, "session", sessionId, "run", runId), (rs, rowNum) -> readStep(rs));
    }

    /** 一次取回近期各轮中有结果的工具步骤，包括已回传给模型的工具错误。 */
    public Map<String, List<Step>> toolStepsByRun(Session session, List<String> runIds) {
        if (runIds.isEmpty()) {
            return Map.of();
        }
        Map<String, List<Step>> steps = new HashMap<>();
        queries.query(SELECT_STEPS + """
                AND run_id IN (:runs) AND tool_name IS NOT NULL AND result_json IS NOT NULL
                ORDER BY run_id, step_number
                """, Map.of("user", session.userId(), "session", session.sessionId(), "runs", runIds), rs -> {
            steps.computeIfAbsent(rs.getString("run_id"), id -> new ArrayList<>()).add(readStep(rs));
        });
        return steps;
    }

    private Step readStep(ResultSet rs) throws SQLException {
        String arguments = rs.getString("arguments_json");
        String result = rs.getString("result_json");
        try {
            ToolExecution execution = result == null ? null : new ToolExecution(
                    reader.readValue(result, ToolResult.class), rs.getBoolean("function_entered"), rs.getLong("duration_ms"));
            return new Step(rs.getInt("step_number"), rs.getString("parse_status"), rs.getString("error_path"),
                    rs.getString("end_reason"), rs.getString("reasoning_summary"), rs.getString("tool_name"),
                    arguments == null ? null : reader.readTree(arguments), execution);
        } catch (java.io.IOException error) {
            throw new SQLException("工具轨迹 JSON 无法读取", error);
        }
    }
}
