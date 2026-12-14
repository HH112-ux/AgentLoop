package com.example.agentloop.agent;

import com.example.agentloop.llm.FakeLlmClient;
import com.example.agentloop.llm.LlmClient;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.model.ToolCall;
import com.example.agentloop.repository.MessageRepository;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.repository.TraceRepository.Step;
import com.example.agentloop.session.SessionAccessException;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.session.StoredMessage;
import com.example.agentloop.tool.Tool;
import com.example.agentloop.tool.ToolExecutor;
import com.example.agentloop.tool.ToolRegistry;
import com.example.agentloop.tool.ToolResult;
import com.example.agentloop.tool.impl.TodoTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext
class AgentRuntimeTest {
    private static final String MISSING_ANSWER = """
            {"type":"final","reasoning_summary":"已收到消息"}
            """;
    private static final String ACK = """
            {"type":"final","answer":"记住了。","reasoning_summary":"已收到消息"}
            """;
    private static final ChatMessage SYSTEM = new ChatMessage("system", SystemPrompt.TEXT);
    private static final ChatMessage INTERVIEW = new ChatMessage("user", "我周五面试");
    private static final ChatMessage REPLY = new ChatMessage("assistant", "记住了。");

    @TempDir
    static Path directory;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + directory.resolve("runtime.db"));
    }

    @Autowired SessionService sessions;
    @Autowired ContextBuilder contextBuilder;
    @Autowired OutputParser parser;
    @Autowired ToolRegistry toolRegistry;
    @Autowired ToolExecutor toolExecutor;
    @MockitoSpyBean TodoTool todo;
    @Autowired TraceRepository traces;
    @Autowired TransactionTemplate transactions;
    private String sessionId;

    @BeforeEach
    void createSession() {
        sessionId = sessions.createSession("Alice");
    }

    private AgentRuntime runtime(FakeLlmClient fake) {
        return new AgentRuntime(fake, parser, contextBuilder, sessions, traces, transactions, toolExecutor);
    }

    @Test
    void savesDirectAnswerWithTheSameRunIdAsTheTrace() {
        FakeLlmClient fake = new FakeLlmClient(ACK);
        RunResult result = runtime(fake).run("Alice", sessionId, INTERVIEW.content());

        assertThat(fake.snapshots()).containsExactly(List.of(SYSTEM, toolDefinitionsMessage(), INTERVIEW));
        assertSavedTurn(result);
        assertThat(traces.findByRun("Alice", sessionId, result.runId()))
                .containsExactly(new Step(1, "ok", null, "final"));
        assertThat(traces.findByRun("Bob", sessionId, result.runId())).isEmpty();
    }

    @Test
    void includesRegisteredToolDefinitionsImmediatelyAfterTheSystemPrompt(@Autowired ObjectMapper mapper,
                                                                          @Autowired List<Tool> tools) throws Exception {
        FakeLlmClient fake = new FakeLlmClient(ACK);

        runtime(fake).run("Alice", sessionId, INTERVIEW.content());

        List<ChatMessage> request = fake.snapshots().getFirst();
        assertThat(request).containsExactly(SYSTEM, toolDefinitionsMessage(), INTERVIEW);
        String content = request.get(1).content();
        JsonNode definitions = mapper.readTree(content.substring("可用工具：".length()));
        assertThat(definitions.isArray()).isTrue();
        assertThat(definitions).hasSize(tools.size());
        assertThat(tools).extracting(Tool::name).contains("calculator", "search", "todo");
        for (Tool tool : tools) {
            assertThat(definitions).filteredOn(item -> item.path("name").asText().equals(tool.name()))
                    .singleElement().satisfies(item -> {
                        assertThat(item.path("description").asText()).isEqualTo(tool.description());
                        assertThat(item.path("parameters")).isEqualTo(tool.parametersSchema());
                    });
        }
    }

    @Test
    void passesTheVerifiedSessionSeparatelyFromTodoArguments(@Autowired AgentRuntime runtime) {
        ToolCall call = assertInstanceOf(ToolCall.class, parser.parse("""
                {"type":"tool_call","tool_name":"todo","arguments":{"action":"add","title":"复核 130"},
                 "reasoning_summary":"记录待办"}
                """));
        assertThrows(SessionAccessException.class, () -> runtime.executeTool("Bob", sessionId, call));
        verify(todo, never()).execute(any(), any());

        ToolResult added = runtime.executeTool("Alice", sessionId, call);
        assertThat(added.status()).isEqualTo("success");
        ArgumentCaptor<JsonNode> arguments = ArgumentCaptor.forClass(JsonNode.class);
        ArgumentCaptor<ExecutionContext> context = ArgumentCaptor.forClass(ExecutionContext.class);
        verify(todo).execute(arguments.capture(), context.capture());
        assertThat(arguments.getValue()).isEqualTo(call.arguments());
        assertThat(arguments.getValue().properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("action", "title");
        assertThat(context.getValue().userId()).isEqualTo("Alice");
        assertThat(context.getValue().sessionId()).isEqualTo(sessionId);
        assertThat(context.getValue().runId()).isNotBlank();
    }

    @Test
    void repairsMissingAnswerOnceAndSavesOneTurn() {
        FakeLlmClient fake = new FakeLlmClient(MISSING_ANSWER, ACK);
        RunResult result = runtime(fake).run("Alice", sessionId, INTERVIEW.content());

        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).hasSize(2);
        assertThat(calls.getFirst()).containsExactly(SYSTEM, toolDefinitionsMessage(), INTERVIEW);
        List<ChatMessage> retry = calls.getLast();
        assertThat(retry).hasSize(calls.getFirst().size() + 1);
        assertThat(retry.subList(0, retry.size() - 1)).isEqualTo(calls.getFirst());
        assertThat(retry.getLast().role()).isEqualTo("system");
        assertThat(retry.getLast().content()).contains("$.answer", "JSON");
        assertThat(traces.findByRun("Alice", sessionId, result.runId())).containsExactly(
                new Step(1, "error", "$.answer", null), new Step(2, "ok", null, "final"));
        assertSavedTurn(result);
    }

    @Test
    void stopsAfterTwoParseErrorsAndKeepsBothPathsOnlyInTrace() {
        FakeLlmClient fake = new FakeLlmClient(MISSING_ANSWER, "{");
        RunResult result = runtime(fake).run("Alice", sessionId, INTERVIEW.content());

        assertThat(fake.snapshots()).hasSize(2);
        assertThat(result.answer()).isNull();
        assertThat(result.errorCode()).isEqualTo("output_parse_failed");
        assertThat(traces.findByRun("Alice", sessionId, result.runId())).containsExactly(
                new Step(1, "error", "$.answer", null), new Step(2, "error", "$", "output_parse_failed"));
        assertThat(sessions.history("Alice", sessionId)).isEmpty();
    }

    @Test
    void stopsOnToolCallWithoutSavingAnAnswer() {
        FakeLlmClient fake = new FakeLlmClient("""
                {"type":"tool_call","tool_name":"calculator","arguments":{"expression":"18 * 7"},"reasoning_summary":"需要计算"}
                """);
        RunResult result = runtime(fake).run("Alice", sessionId, "计算 18 × 7");

        assertThat(fake.snapshots()).hasSize(1);
        assertThat(result.answer()).isNull();
        assertThat(result.errorCode()).isEqualTo("tools_unavailable");
        assertThat(traces.findByRun("Alice", sessionId, result.runId()))
                .containsExactly(new Step(1, "ok", null, "tools_unavailable"));
        assertThat(sessions.history("Alice", sessionId)).isEmpty();
    }

    @Test
    void rejectsAnotherUserBeforeCallingTheModel() {
        FakeLlmClient fake = new FakeLlmClient();
        assertThrows(SessionAccessException.class, () -> runtime(fake).run("Bob", sessionId, "我哪天面试"));
        assertThat(fake.snapshots()).isEmpty();
        assertThat(sessions.history("Alice", sessionId)).isEmpty();
    }

    @Test
    void recallsThePreviousTurnAndIncludesTheFollowUpExactlyOnce() {
        FakeLlmClient fake = new FakeLlmClient(ACK, """
                {"type":"final","answer":"周五。","reasoning_summary":"上一轮说明了面试日期"}
                """);
        RunResult first = runtime(fake).run("Alice", sessionId, INTERVIEW.content());
        assertSavedTurn(first);
        RunResult second = runtime(fake).run("Alice", sessionId, "我哪天面试");

        assertThat(fake.snapshots()).hasSize(2);
        assertThat(fake.snapshots().get(1)).containsExactly(
                SYSTEM, toolDefinitionsMessage(), INTERVIEW, REPLY, new ChatMessage("user", "我哪天面试"));
        assertThat(second.answer()).isEqualTo("周五。");
        assertThat(second.runId()).isNotEqualTo(first.runId());
        assertThat(sessions.history("Alice", sessionId)).extracting(StoredMessage::runId)
                .containsExactly(first.runId(), first.runId(), second.runId(), second.runId());
    }

    @Test
    void placesTheSummaryBeforeOnlyCompleteUncoveredTurns(@Autowired MessageRepository messages) {
        sessions.saveTurn("Alice", sessionId, "old", "旧问题", "旧答复");
        long through = sessions.history("Alice", sessionId).getLast().messageId();
        sessions.updateSummary("Alice", sessionId, "准备面试", through);
        sessions.saveTurn("Alice", sessionId, "recent", INTERVIEW.content(), REPLY.content());
        String other = sessions.createSession("Alice");
        sessions.saveTurn("Alice", other, "recent", "另一窗口", "其他答复");
        messages.insert("Alice", sessionId, "incomplete", "user", "半轮消息");

        FakeLlmClient fake = new FakeLlmClient(ACK);
        runtime(fake).run("Alice", sessionId, "我哪天面试");

        assertThat(fake.snapshots().getFirst()).containsExactly(SYSTEM, toolDefinitionsMessage(),
                new ChatMessage("system", "会话摘要：准备面试"), INTERVIEW, REPLY, new ChatMessage("user", "我哪天面试"));
    }

    @Test
    void limitsHistoryByWholeTurnsInChronologicalOrder() {
        for (int i = 1; i <= 11; i++) {
            sessions.saveTurn("Alice", sessionId, "run-" + i, "问题" + i, "答复" + i);
        }
        FakeLlmClient fake = new FakeLlmClient(ACK);
        runtime(fake).run("Alice", sessionId, "继续");

        List<ChatMessage> request = fake.snapshots().getFirst();
        assertThat(request).hasSize(23).startsWith(SYSTEM, toolDefinitionsMessage())
                .endsWith(new ChatMessage("user", "继续"));
        for (int i = 2; i <= 11; i++) {
            assertThat(request.get(2 * i - 2)).isEqualTo(new ChatMessage("user", "问题" + i));
            assertThat(request.get(2 * i - 1)).isEqualTo(new ChatMessage("assistant", "答复" + i));
        }
    }

    @Test
    void rollsBackTheTurnIfTheFinalTraceCannotBeSaved(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TRIGGER fail_final_trace BEFORE INSERT ON traces
                WHEN NEW.end_reason = 'final'
                BEGIN
                    SELECT RAISE(ABORT, 'trace insert failed');
                END
                """);
        try {
            FakeLlmClient fake = new FakeLlmClient(MISSING_ANSWER, ACK);
            assertThrows(DataAccessException.class, () -> runtime(fake).run("Alice", sessionId, INTERVIEW.content()));
            assertThat(sessions.history("Alice", sessionId)).isEmpty();
            assertThat(jdbc.queryForList("SELECT error_path FROM traces WHERE user_id = ? AND session_id = ?",
                    String.class, "Alice", sessionId)).containsExactly("$.answer");
        } finally {
            jdbc.execute("DROP TRIGGER fail_final_trace");
        }
    }

    @Test
    void springCallsTheModelOutsideTransactionsOnBothAttempts(@Autowired AgentRuntime runtime,
                                                              @Autowired ModelConfig model) {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        RunResult result = runtime.run("Alice", sessionId, INTERVIEW.content());
        assertThat(model.fake.snapshots()).hasSize(2);
        assertSavedTurn(result);
    }

    private void assertSavedTurn(RunResult result) {
        assertThat(result.runId()).isNotBlank();
        assertThat(result.answer()).isEqualTo(REPLY.content());
        assertThat(result.errorCode()).isNull();
        List<StoredMessage> history = sessions.history("Alice", sessionId);
        assertThat(history).extracting(StoredMessage::message).containsExactly(INTERVIEW, REPLY);
        assertThat(history).extracting(StoredMessage::runId).containsExactly(result.runId(), result.runId());
    }

    private ChatMessage toolDefinitionsMessage() {
        return new ChatMessage("system", "可用工具：" + toolRegistry.modelDefinitionsJson());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ModelConfig {
        private final FakeLlmClient fake = new FakeLlmClient(MISSING_ANSWER, ACK);

        @Bean
        LlmClient transactionCheckingClient() {
            return messages -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                return fake.chat(messages);
            };
        }
    }
}
