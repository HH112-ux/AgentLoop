package com.example.agentloop.session;

import com.example.agentloop.AgentLoopApplication;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.repository.MessageRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionServiceTest {
    @TempDir
    Path directory;

    private ConfigurableApplicationContext context;
    private SessionService sessions;
    private String databaseUrl;

    @BeforeEach
    void openDatabase() {
        databaseUrl = "jdbc:sqlite:" + directory.resolve("sessions.db");
        context = new SpringApplicationBuilder(AgentLoopApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                .run("--spring.datasource.url=" + databaseUrl, "--logging.level.root=WARN");
        sessions = context.getBean(SessionService.class);
    }

    @AfterEach
    void closeDatabase() {
        context.close();
    }

    @Test
    void keepsWindowsAndSummariesSeparateAcrossRestart() {
        String a = sessions.createSession("Alice");
        String b = sessions.createSession("Alice");
        String c = sessions.createSession("Bob");
        assertNotEquals(a, b);
        assertEquals(new Session("Alice", a, "", 0), sessions.requireOwned("Alice", a));
        assertTrue(sessions.history("Alice", a).isEmpty());

        sessions.saveTurn("Alice", a, "run-9", "A 的第一问", "A 的第一答");
        sessions.saveTurn("Alice", b, "run-9", "B 的问题", "B 的答复");
        sessions.saveTurn("Bob", c, "run-9", "C 的问题", "C 的答复");
        sessions.saveTurn("Alice", a, "run-1", "A 的追问", "A 的第二答");

        List<StoredMessage> historyA = sessions.history("Alice", a);
        assertEquals(List.of("run-9", "run-9", "run-1", "run-1"),
                historyA.stream().map(StoredMessage::runId).toList());
        assertEquals(List.of(new ChatMessage("user", "A 的第一问"), new ChatMessage("assistant", "A 的第一答"),
                        new ChatMessage("user", "A 的追问"), new ChatMessage("assistant", "A 的第二答")),
                historyA.stream().map(StoredMessage::message).toList());
        long endA = historyA.get(1).messageId();
        long endB = sessions.history("Alice", b).getLast().messageId();
        long endC = sessions.history("Bob", c).getLast().messageId();
        sessions.updateSummary("Alice", a, "A 只摘要第一轮", endA);
        sessions.updateSummary("Alice", b, "B 的摘要", endB);
        sessions.updateSummary("Bob", c, "C 的摘要", endC);

        closeDatabase();
        openDatabase();

        assertEquals(historyA, sessions.history("Alice", a));
        assertEquals(List.of(new ChatMessage("user", "B 的问题"), new ChatMessage("assistant", "B 的答复")),
                sessions.history("Alice", b).stream().map(StoredMessage::message).toList());
        assertEquals(List.of(new ChatMessage("user", "C 的问题"), new ChatMessage("assistant", "C 的答复")),
                sessions.history("Bob", c).stream().map(StoredMessage::message).toList());
        assertEquals(new Session("Alice", a, "A 只摘要第一轮", endA), sessions.requireOwned("Alice", a));
        assertEquals(new Session("Alice", b, "B 的摘要", endB), sessions.requireOwned("Alice", b));
        assertEquals(new Session("Bob", c, "C 的摘要", endC), sessions.requireOwned("Bob", c));
    }

    @Test
    void rejectsAnotherUsersReadsAndWrites() {
        String a = sessions.createSession("Alice");
        sessions.saveTurn("Alice", a, "run-1", "Alice 的问题", "Alice 的答复");
        List<StoredMessage> original = sessions.history("Alice", a);
        long end = original.getLast().messageId();
        sessions.updateSummary("Alice", a, "Alice 的摘要", end);

        assertThrows(SessionAccessException.class, () -> sessions.requireOwned("Bob", a));
        assertThrows(SessionAccessException.class, () -> sessions.history("Bob", a));
        assertThrows(SessionAccessException.class,
                () -> sessions.saveTurn("Bob", a, "run-2", "Bob 的问题", "Bob 的答复"));
        assertThrows(SessionAccessException.class, () -> sessions.updateSummary("Bob", a, "Bob 的摘要", end));
        assertEquals(original, sessions.history("Alice", a));
        assertEquals(new Session("Alice", a, "Alice 的摘要", end), sessions.requireOwned("Alice", a));
    }

    @Test
    void foreignKeyRejectsAnOwnerMismatchEvenOnDirectInsert() {
        String a = sessions.createSession("Alice");
        sessions.createSession("Bob");
        MessageRepository messages = context.getBean(MessageRepository.class);

        DataAccessException error = assertThrows(DataAccessException.class,
                () -> messages.insert("Bob", a, "run-1", "user", "错误归属"));
        assertTrue(error.getMostSpecificCause().getMessage().contains("FOREIGN KEY constraint failed"));
        assertTrue(messages.history("Bob", a).isEmpty());
    }

    @Test
    void onlyAdvancesSummaryToAnAnswerInTheSameWindow() {
        String a = sessions.createSession("Alice");
        String b = sessions.createSession("Alice");
        sessions.saveTurn("Alice", a, "run-1", "一问", "一答");
        sessions.saveTurn("Alice", a, "run-2", "二问", "二答");
        sessions.saveTurn("Alice", b, "run-3", "B 问", "B 答");
        List<StoredMessage> history = sessions.history("Alice", a);
        long endB = sessions.history("Alice", b).getLast().messageId();
        sessions.updateSummary("Alice", a, "第一轮", history.get(1).messageId());
        assertThrows(IllegalArgumentException.class,
                () -> sessions.updateSummary("Alice", a, "半轮", history.get(2).messageId()));
        assertThrows(IllegalArgumentException.class, () -> sessions.updateSummary("Alice", a, "其他窗口", endB));
        sessions.updateSummary("Alice", a, "两轮", history.getLast().messageId());
        assertThrows(IllegalArgumentException.class,
                () -> sessions.updateSummary("Alice", a, "旧摘要", history.get(1).messageId()));
        assertEquals(new Session("Alice", a, "两轮", history.getLast().messageId()), sessions.requireOwned("Alice", a));
    }

    @Test
    void rollsBackUserMessageWhenAssistantInsertFails() {
        String a = sessions.createSession("Alice");
        sessions.saveTurn("Alice", a, "saved", "已提交的问题", "已提交的答复");
        // ABORT 仅撤销当前语句。触发条件证明同一轮的第一条消息已经写入。
        context.getBean(JdbcTemplate.class).execute("""
                CREATE TRIGGER fail_assistant BEFORE INSERT ON messages
                WHEN NEW.role = 'assistant' AND EXISTS (
                    SELECT 1 FROM messages
                    WHERE user_id = NEW.user_id AND session_id = NEW.session_id
                      AND run_id = NEW.run_id AND role = 'user'
                )
                BEGIN
                    SELECT RAISE(ABORT, 'assistant insert failed after user');
                END
                """);

        DataAccessException error = assertThrows(DataAccessException.class,
                () -> sessions.saveTurn("Alice", a, "failed", "待回滚的问题", "触发失败的答复"));
        assertTrue(error.getMostSpecificCause().getMessage().contains("assistant insert failed after user"));

        JdbcTemplate fresh = new JdbcTemplate(new DriverManagerDataSource(databaseUrl));
        String count = "SELECT COUNT(*) FROM messages WHERE user_id = ? AND session_id = ? AND run_id = ?";
        assertEquals(0, fresh.queryForObject(count, Integer.class, "Alice", a, "failed"));
        assertEquals(2, fresh.queryForObject(count, Integer.class, "Alice", a, "saved"));
    }
}
