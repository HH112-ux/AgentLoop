package com.example.agentloop.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class TodoRepository {
    public record Todo(long todoId, String title, boolean completed) {
    }

    private static final RowMapper<Todo> TODO = (rs, rowNum) ->
            new Todo(rs.getLong("todo_id"), rs.getString("title"), rs.getBoolean("completed"));

    private final JdbcTemplate jdbc;

    public TodoRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Todo add(String userId, String sessionId, String title) {
        return jdbc.queryForObject("""
                INSERT INTO todos (user_id, session_id, title) VALUES (?, ?, ?)
                RETURNING todo_id, title, completed
                """, TODO, userId, sessionId, title);
    }

    public List<Todo> list(String userId, String sessionId) {
        return jdbc.query("""
                SELECT todo_id, title, completed FROM todos
                WHERE user_id = ? AND session_id = ?
                ORDER BY todo_id
                """, TODO, userId, sessionId);
    }

    public int complete(String userId, String sessionId, long todoId) {
        return jdbc.update("""
                UPDATE todos SET completed = 1
                WHERE user_id = ? AND session_id = ? AND todo_id = ? AND completed = 0
                """, userId, sessionId, todoId);
    }

    public boolean isCompleted(String userId, String sessionId, long todoId) {
        return jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM todos
                    WHERE user_id = ? AND session_id = ? AND todo_id = ? AND completed = 1
                )
                """, Boolean.class, userId, sessionId, todoId);
    }
}
