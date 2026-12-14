package com.example.agentloop.repository;

import com.example.agentloop.session.Session;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public class SessionRepository {
    private final JdbcTemplate jdbc;

    public SessionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String userId, String sessionId) {
        jdbc.update("INSERT INTO sessions (user_id, session_id) VALUES (?, ?)", userId, sessionId);
    }

    public Optional<Session> find(String userId, String sessionId) {
        return jdbc.query("""
                SELECT user_id, session_id, summary, summary_through_message_id
                FROM sessions
                WHERE user_id = ? AND session_id = ?
                """, (rs, rowNum) -> new Session(rs.getString("user_id"), rs.getString("session_id"),
                rs.getString("summary"), rs.getLong("summary_through_message_id")),
                userId, sessionId).stream().findFirst();
    }

    public boolean exists(String sessionId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM sessions WHERE session_id = ?)
                """, Boolean.class, sessionId));
    }

    public int advanceSummary(Session previous, String summary, long throughMessageId) {
        return jdbc.update("""
                UPDATE sessions
                SET summary = ?, summary_through_message_id = ?
                WHERE user_id = ? AND session_id = ?
                  AND summary_through_message_id = ? AND summary_through_message_id < ?
                  AND EXISTS (
                      SELECT 1 FROM messages m
                      WHERE m.user_id = sessions.user_id AND m.session_id = sessions.session_id
                        AND m.message_id = ? AND m.role = 'assistant'
                  )
                """, summary, throughMessageId, previous.userId(), previous.sessionId(),
                previous.summaryThroughMessageId(), throughMessageId, throughMessageId);
    }
}
