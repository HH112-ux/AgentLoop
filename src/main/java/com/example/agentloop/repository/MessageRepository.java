package com.example.agentloop.repository;

import com.example.agentloop.model.ChatMessage;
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
}
