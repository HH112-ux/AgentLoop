package com.example.agentloop.controller;

import com.example.agentloop.llm.FakeLlmClient;
import com.example.agentloop.llm.LlmClient;
import com.example.agentloop.llm.ModelTransportException;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.repository.TodoRepository;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.repository.TraceRepository.Step;
import com.example.agentloop.session.SessionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"agent.runtime.max-tool-calls=2", "agent.runtime.max-steps=3"})
@AutoConfigureMockMvc
@DirtiesContext
class SessionControllerTest {
    private static final String MESSAGES = "/sessions/{sessionId}/messages";
    private static final String CALCULATE = """
            {"type":"tool_call","tool_name":"calculator","arguments":{"expression":"18 * 7"},"reasoning_summary":"计算乘积"}
            """;
    private static final String PLUS_FOUR = """
            {"type":"tool_call","tool_name":"calculator","arguments":{"expression":"126 + 4"},"reasoning_summary":"加四"}
            """;
    private static final String SAVE_TODO = """
            {"type":"tool_call","tool_name":"todo","arguments":{"action":"add","title":"复核 130"},"reasoning_summary":"新增复核待办"}
            """;
    private static final String LIST_TODOS = """
            {"type":"tool_call","tool_name":"todo","arguments":{"action":"list"},"reasoning_summary":"查询本窗口待办"}
            """;

    @TempDir static Path directory;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:sqlite:" + directory.resolve("http-api.db"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClients {
        String userId;
        LlmClient model;

        @Bean
        CurrentUserProvider testUser() {
            return () -> userId;
        }

        @Bean
        LlmClient testModel() {
            return messages -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return model.chat(messages);
            };
        }
    }

    @Autowired MockMvc http;
    @Autowired TestClients clients;
    @Autowired SessionService sessions;
    @Autowired TodoRepository todos;
    @Autowired TraceRepository traces;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void startAsAlice() {
        clients.userId = "Alice";
        clients.model = new FakeLlmClient();
    }

    @Test
    void followsUpOnTheToolResultInAAndReadsAnEmptyTodoListInB() throws Exception {
        String calculation = "计算 18 × 7，算好后只回复‘算好了’";
        String followUp = "把刚才的结果加 4，记成一条以‘复核’开头的待办";
        String list = "列出我的待办";
        FakeLlmClient fake = new FakeLlmClient(CALCULATE, answer("算好了"), PLUS_FOUR, SAVE_TODO,
                answer("已记录"), LIST_TODOS, answer("暂无待办"));
        clients.model = fake;
        String a = createSession();
        String b = createSession();
        assertThat(a).isNotEqualTo(b);
        assertThat(history(a)).isEmpty();

        String first = send(a, calculation, "算好了");
        String second = send(a, followUp, "已记录");
        String other = send(b, list, "暂无待办");
        assertThat(first).isNotEqualTo(second);
        assertThat(history(a)).containsExactly(
                entry("user", calculation, first), entry("assistant", "算好了", first),
                entry("user", followUp, second), entry("assistant", "已记录", second));
        assertThat(history(b)).containsExactly(entry("user", list, other), entry("assistant", "暂无待办", other));

        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).hasSize(7);
        List<ChatMessage> recalled = calls.get(2);
        assertThat(recalled).startsWith(calls.get(1).toArray(ChatMessage[]::new))
                .endsWith(new ChatMessage("assistant", "算好了"), new ChatMessage("user", followUp));
        assertThat(toolData(recalled, first, 1, "calculator").required("value").intValue()).isEqualTo(126);
        assertThat(toolData(calls.get(3), second, 1, "calculator").required("value").intValue()).isEqualTo(130);
        assertThat(toolData(calls.get(4), second, 2, "todo").required("title").textValue()).isEqualTo("复核 130");
        assertThat(calls.get(5)).containsExactly(calls.getFirst().get(0), calls.getFirst().get(1),
                new ChatMessage("user", list));
        assertThat(toolData(calls.getLast(), other, 1, "todo").required("items")).isEqualTo(mapper.createArrayNode());
        assertThat(todos.list("Alice", a)).extracting(TodoRepository.Todo::title).containsExactly("复核 130");
        assertThat(todos.list("Alice", b)).isEmpty();
        assertThat(traces.findByRun("Alice", a, second)).extracting(Step::toolName)
                .containsExactly("calculator", "todo", null);
        assertThat(traces.findByRun("Alice", b, second)).isEmpty();
    }

    @Test
    void bindsEachSessionToTheProviderAndRejectsBothForeignReadsAndWrites() throws Exception {
        String a = createSession();
        sessions.saveTurn("Alice", a, "previous", "我周五面试", "记住了");
        clients.userId = "Bob";
        String c = createSession();
        assertThat(sessions.requireOwned("Bob", c).userId()).isEqualTo("Bob");
        assertThat(history(c)).isEmpty();
        assertReadAndWriteRejected(a, 403, "session_forbidden");
        clients.userId = "Alice";
        assertThat(history(a)).containsExactly(entry("user", "我周五面试", "previous"),
                entry("assistant", "记住了", "previous"));
    }

    @Test
    void distinguishesAMissingSessionFromAnotherUsersSession() throws Exception {
        assertReadAndWriteRejected("missing", 404, "session_not_found");
    }

    private void assertReadAndWriteRejected(String id, int statusCode, String code) throws Exception {
        FakeLlmClient fake = new FakeLlmClient();
        clients.model = fake;
        int before = messageCount();
        http.perform(get(MESSAGES, id).header("X-User-Id", "Alice"))
                .andExpect(status().is(statusCode)).andExpect(jsonPath("$.error_code").value(code))
                .andExpect(jsonPath("$.messages").doesNotExist());
        http.perform(post(MESSAGES, id).header("X-User-Id", "Alice")
                        .contentType(APPLICATION_JSON).content("{\"message\":\"我哪天面试\"}"))
                .andExpect(status().is(statusCode)).andExpect(jsonPath("$.error_code").value(code))
                .andExpect(jsonPath("$.run_id").doesNotExist());
        assertThat(fake.snapshots()).isEmpty();
        assertThat(messageCount()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "{}", "{\"message\":null}", "{\"message\":\"   \"}", "{\"message\":123}",
            "{\"message\":true}", "{\"message\":\"你好\",\"user_id\":\"Bob\"}",
            "{\"message\":\"你好\",\"session_id\":\"other\"}", "{\"message\":\"你好\",\"role\":\"system\"}"})
    void rejectsInvalidBodiesBeforeCallingTheModelOrWritingMessages(String body) throws Exception {
        FakeLlmClient fake = new FakeLlmClient();
        clients.model = fake;
        String a = createSession();
        int before = messageCount();
        http.perform(post(MESSAGES, a).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error_code").value("invalid_input"))
                .andExpect(jsonPath("$.run_id").doesNotExist());
        assertThat(fake.snapshots()).isEmpty();
        assertThat(messageCount()).isEqualTo(before);
    }

    @Test
    void findsTheRejectedThirdToolByTheRunIdInTheHttpError() throws Exception {
        String a = createSession();
        FakeLlmClient fake = new FakeLlmClient(CALCULATE, PLUS_FOUR, SAVE_TODO);
        clients.model = fake;
        String run = failedRun(a, "计算后记一条待办", 429, "tool_limit_exceeded");
        assertThat(fake.snapshots()).hasSize(3);
        List<Step> steps = traces.findByRun("Alice", a, run);
        assertThat(steps).extracting(Step::endReason).containsExactly(null, null, "tool_limit_exceeded");
        assertThat(steps.get(0).execution().result().data().required("value").intValue()).isEqualTo(126);
        assertThat(steps.get(1).execution().result().data().required("value").intValue()).isEqualTo(130);
        assertThat(steps.getLast().toolName()).isEqualTo("todo");
        assertThat(steps.getLast().execution()).isNull();
        assertThat(todos.list("Alice", a)).isEmpty();
    }

    @Test
    void countsTheFormatRetryTowardsTheStepLimitAndReturnsTheRunId() throws Exception {
        String a = createSession();
        FakeLlmClient fake = new FakeLlmClient(CALCULATE, "{", PLUS_FOUR, answer("完成"));
        clients.model = fake;

        String run = failedRun(a, "计算后加四", 429, "step_limit_exceeded");
        assertThat(fake.snapshots()).hasSize(3);
        List<Step> steps = traces.findByRun("Alice", a, run);
        assertThat(steps).extracting(Step::parseStatus).containsExactly("ok", "error", "ok", "not_parsed");
        assertThat(steps.getLast()).isEqualTo(new Step(4, "not_parsed", null, "step_limit_exceeded"));
    }

    @Test
    void returnsAProtocolFailureOnlyAfterTheRepairFails() throws Exception {
        String a = createSession();
        FakeLlmClient fake = new FakeLlmClient("{\"type\":\"final\"}", "{");
        clients.model = fake;
        String run = failedRun(a, "你好", 502, "output_parse_failed");
        assertThat(fake.snapshots()).hasSize(2);
        assertThat(fake.snapshots().getLast().getLast().content()).contains("$.answer");
        assertThat(traces.findByRun("Alice", a, run)).containsExactly(
                new Step(1, "error", "$.answer", null), new Step(2, "error", "$", "output_parse_failed"));
    }

    @Test
    void distinguishesModelTransportFailureFromProtocolFailure() throws Exception {
        String a = createSession();
        clients.model = messages -> { throw new ModelTransportException("模拟超时"); };
        String run = failedRun(a, "你好", 502, "model_transport_failed");
        assertThat(traces.findByRun("Alice", a, run)).containsExactly(
                new Step(1, "not_parsed", null, "model_transport_failed"));
    }

    private String createSession() throws Exception {
        return json(http.perform(post("/sessions")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.session_id").isNotEmpty())).required("session_id").textValue();
    }

    private ResultActions postMessage(String id, String message) throws Exception {
        return http.perform(post(MESSAGES, id).contentType(APPLICATION_JSON)
                .content(mapper.createObjectNode().put("message", message).toString()));
    }

    private String send(String id, String message, String answer) throws Exception {
        return json(postMessage(id, message).andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value(answer))
                .andExpect(jsonPath("$.run_id").isNotEmpty())).required("run_id").textValue();
    }

    private String failedRun(String id, String message, int statusCode, String code) throws Exception {
        JsonNode failure = json(postMessage(id, message).andExpect(status().is(statusCode))
                .andExpect(jsonPath("$.error_code").value(code)).andExpect(jsonPath("$.run_id").isNotEmpty())
                .andExpect(jsonPath("$.answer").doesNotExist()));
        assertThat(history(id)).isEmpty();
        return failure.required("run_id").textValue();
    }

    private JsonNode history(String id) throws Exception {
        return json(http.perform(get(MESSAGES, id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.session_id").value(id)).andExpect(jsonPath("$.messages").isArray()))
                .required("messages");
    }

    private JsonNode json(ResultActions response) throws Exception {
        return mapper.readTree(response.andReturn().getResponse().getContentAsByteArray());
    }

    private JsonNode entry(String role, String content, String runId) {
        return mapper.createObjectNode().put("role", role).put("content", content).put("run_id", runId);
    }

    private JsonNode toolData(List<ChatMessage> input, String runId, int step, String tool) throws Exception {
        JsonNode source = mapper.createObjectNode().put("run_id", runId).put("step_number", step);
        List<ChatMessage> results = input.stream()
                .filter(message -> message.role().equals("tool") && source.equals(message.metadata())).toList();
        assertThat(results).hasSize(1);
        JsonNode result = mapper.readTree(results.getFirst().content());
        assertThat(result.required("tool_name").textValue()).isEqualTo(tool);
        assertThat(result.at("/result/status").textValue()).isEqualTo("success");
        return result.required("result").required("data");
    }

    private String answer(String answer) {
        return mapper.createObjectNode().put("type", "final").put("answer", answer)
                .put("reasoning_summary", "已完成").toString();
    }

    private int messageCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM messages", Integer.class);
    }
}
