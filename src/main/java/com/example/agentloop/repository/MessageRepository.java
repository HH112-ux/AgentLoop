package com.example.agentloop.repository;

import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.session.Session;
import com.example.agentloop.session.StoredMessage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class MessageRepository {
    private final JdbcTemplate jdbc;

    public MessageRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String userId, String sessionId, String runId, String role, String content) {
        jdbc.update("""
                INSERT INTO messages (user_id, session_id, run_id, role, content)
                VALUES (?, ?, ?, ?, ?)
                """, userId, sessionId, runId, role, content);
    }

    public List<StoredMessage> history(String userId, String sessionId) {
        return jdbc.query("""
                SELECT message_id, run_id, role, content
                FROM messages
                WHERE user_id = ? AND session_id = ?
                ORDER BY message_id ASC
                """, (rs, rowNum) -> new StoredMessage(rs.getLong("message_id"), rs.getString("run_id"),
                new ChatMessage(rs.getString("role"), rs.getString("content"))), userId, sessionId);
    }

    public record Turn(String runId, String input, String answer, long answerMessageId) {
    }

    public List<Turn> uncoveredTurns(Session session) {
        return jdbc.query("""
                SELECT a.run_id, u.content AS input, a.content AS answer, a.message_id AS answer_id
                FROM messages a JOIN messages u USING (user_id, session_id, run_id)
                WHERE a.user_id = ? AND a.session_id = ?
                  AND a.role = 'assistant' AND u.role = 'user'
                  AND u.message_id > ? AND a.message_id > u.message_id
                ORDER BY a.message_id
                """, (rs, rowNum) -> new Turn(rs.getString("run_id"), rs.getString("input"),
                rs.getString("answer"), rs.getLong("answer_id")),
                session.userId(), session.sessionId(), session.summaryThroughMessageId());
    }
}
