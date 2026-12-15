package com.example.agentloop.agent;

import com.example.agentloop.llm.FakeLlmClient;
import com.example.agentloop.llm.LlmClient;
import com.example.agentloop.llm.ModelTransportException;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.model.ToolCall;
import com.example.agentloop.repository.MessageRepository;
import com.example.agentloop.repository.SessionRepository;
import com.example.agentloop.repository.TodoRepository;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.repository.TraceRepository.Step;
import com.example.agentloop.session.SessionAccessException;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.session.StoredMessage;
import com.example.agentloop.tool.Tool;
import com.example.agentloop.tool.ToolExecutor;
import com.example.agentloop.tool.ToolRegistry;
import com.example.agentloop.tool.ToolResult;
import com.example.agentloop.tool.impl.CalculatorTool;
import com.example.agentloop.tool.impl.SearchTool;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "agent.runtime.max-tool-calls=1")
@DirtiesContext
class AgentRuntimeTest {
    private static final String MISSING_ANSWER = """
            {"type":"final","reasoning_summary":"已收到消息"}
            """;
    private static final String ACK = """
            {"type":"final","answer":"记住了。","reasoning_summary":"已收到消息"}
            """;
    private static final String CALCULATION = "计算 18 × 7，算好后只回复‘算好了’";
    private static final String CALCULATE = """
            {"type":"tool_call","tool_name":"calculator","arguments":{"expression":"18 * 7"},"reasoning_summary":"需要计算"}
            """;
    private static final String DONE = """
            {"type":"final","answer":"算好了","reasoning_summary":"已取得计算结果"}
            """;
    private static final String SEARCH_WEATHER = """
            {"type":"tool_call","tool_name":"search","arguments":{"query":"上海 周五 天气"},"reasoning_summary":"查天气资料"}
            """;
    private static final String ADD_UMBRELLA = """
            {"type":"tool_call","tool_name":"todo","arguments":{"action":"add","title":"带伞"},"reasoning_summary":"记录带伞提醒"}
            """;
    private static final String UNKNOWN_TOOL = """
            {"type":"tool_call","tool_name":"missing","arguments":{},"reasoning_summary":"请求查询"}
            """;
    private static final String BAD_ARGUMENTS = """
            {"type":"tool_call","tool_name":"calculator","arguments":{"expression":18},"reasoning_summary":"请求计算"}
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
    @Autowired ObjectMapper mapper;
    @Autowired AgentRuntimeProperties properties;
    @Autowired TodoRepository todos;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean SessionRepository sessionRepository;
    @MockitoSpyBean CalculatorTool calculator;
    @MockitoSpyBean SearchTool search;
    @MockitoSpyBean TodoTool todo;
    @Autowired TraceRepository traces;
    @Autowired TransactionTemplate transactions;
    private String sessionId;

    @BeforeEach
    void createSession() {
        sessionId = sessions.createSession("Alice");
    }

    private AgentRuntime runtime(LlmClient client) {
        return runtime(client, properties.maxToolCalls());
    }

    private AgentRuntime runtime(LlmClient client, int maxToolCalls) {
        return runtime(client, maxToolCalls, properties.maxSteps());
    }

    private AgentRuntime runtime(LlmClient client, int maxToolCalls, int maxSteps) {
        return new AgentRuntime(client, parser, contextBuilder, sessions, traces, transactions, toolExecutor,
                new AgentRuntimeProperties(maxToolCalls, maxSteps));
    }

    @Test
    void rejectsANonPositiveStepLimit() {
        assertThrows(IllegalArgumentException.class, () -> new AgentRuntimeProperties(3, 0));
        assertThrows(IllegalArgumentException.class, () -> new AgentRuntimeProperties(3, -1));
    }

    @Test
    void stopsBeforeTheThirdDecisionEvenWithToolBudgetLeft() {
        FakeLlmClient fake = new FakeLlmClient(CALCULATE, CALCULATE, DONE);
        RunResult result = runtime(fake, 3, 2).run("Alice", sessionId, CALCULATION);

        assertThat(result.errorCode()).isEqualTo("step_limit_exceeded");
        assertThat(fake.snapshots()).hasSize(2);
        assertThat(result.toolExecutions()).isEqualTo(2);
        assertThat(trace(result)).hasSize(3).last().isEqualTo(new Step(3, "not_parsed", null, "step_limit_exceeded"));
        assertThat(sessions.history("Alice", sessionId)).isEmpty();
    }

    @Test
    void acceptsAnAnswerOnTheLastStepAfterATool() {
        FakeLlmClient fake = new FakeLlmClient(CALCULATE, DONE);
        RunResult result = runtime(fake, 3, 2).run("Alice", sessionId, CALCULATION);

        assertThat(fake.snapshots()).hasSize(2);
        assertThat(result.answer()).isEqualTo("算好了");
        assertThat(trace(result)).extracting(Step::endReason).containsExactly(null, "final");
        assertThat(sessions.history("Alice", sessionId)).hasSize(2);
    }

    @Test
    void acceptsADirectAnswerWithOneStep() {
        FakeLlmClient fake = new FakeLlmClient(ACK);
        RunResult result = runtime(fake, 3, 1).run("Alice", sessionId, INTERVIEW.content());

        assertThat(fake.snapshots()).hasSize(1);
        assertSavedTurn(result);
    }

    @Test
    void savesDirectAnswerWithTheSameRunIdAsTheTrace() {
        FakeLlmClient fake = new FakeLlmClient(ACK);
        RunResult result = runtime(fake).run("Alice", sessionId, INTERVIEW.content());

        assertThat(fake.snapshots()).containsExactly(List.of(SYSTEM, toolDefinitionsMessage(), INTERVIEW));
        assertSavedTurn(result);
        assertThat(traces.findByRun("Alice", sessionId, result.runId()))
                .containsExactly(Step.answer(1, "已收到消息"));
        assertThat(traces.findByRun("Bob", sessionId, result.runId())).isEmpty();
    }

    @Test
    void includesRegisteredToolDefinitionsImmediatelyAfterTheSystemPrompt(@Autowired List<Tool> tools) throws Exception {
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
                new Step(1, "error", "$.answer", null), Step.answer(2, "已收到消息"));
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
    void letsTheModelReadTheLastCalculationAndFinish() throws Exception {
        assertThat(properties.maxToolCalls()).isOne();
        FakeLlmClient direct = new FakeLlmClient(DONE);
        RunResult first = runtime(direct).run("Alice", sessions.createSession("Alice"), CALCULATION);
        assertThat(first.answer()).isEqualTo("算好了");
        assertThat(first.receivedToolRequests()).isZero();
        assertThat(first.toolExecutions()).isZero();
        verify(calculator, never()).execute(any(), any());
        verify(search, never()).execute(any(), any());
        verify(todo, never()).execute(any(), any());

        FakeLlmClient fake = new FakeLlmClient(CALCULATE, DONE);
        RunResult result = runtime(fake).run("Alice", sessionId, CALCULATION);

        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).hasSize(2);
        assertThat(direct.snapshots()).containsExactly(calls.getFirst());
        assertThat(calls.getFirst()).containsExactly(SYSTEM, toolDefinitionsMessage(), new ChatMessage("user", CALCULATION));
        assertThat(calls.getLast()).hasSize(5).startsWith(calls.getFirst().toArray(ChatMessage[]::new));
        JsonNode calculationResult = toolResult(calls.getLast(), CALCULATE);
        assertThat(calculationResult.required("status").textValue()).isEqualTo("success");
        assertThat(calculationResult.at("/data/value").decimalValue()).isEqualByComparingTo("126");
        verify(calculator).execute(eq(mapper.readTree(CALCULATE).get("arguments")),
                eq(new ExecutionContext("Alice", sessionId, result.runId())));
        verify(sessionRepository).find("Alice", sessionId);
        assertThat(result.answer()).isEqualTo("算好了");
        assertThat(result.errorCode()).isNull();
        assertThat(result.receivedToolRequests()).isOne();
        assertThat(result.acceptedToolRequests()).isOne();
        assertThat(result.toolExecutions()).isOne();
        assertThat(result.formatRepairs()).isZero();
        List<StoredMessage> history = sessions.history("Alice", sessionId);
        assertThat(history).extracting(StoredMessage::message).containsExactly(
                new ChatMessage("user", CALCULATION), new ChatMessage("assistant", "算好了"));
        assertThat(history).extracting(StoredMessage::runId).containsExactly(result.runId(), result.runId());
        List<Step> steps = trace(result);
        assertThat(steps).extracting(Step::number).containsExactly(1, 2);
        Step calculation = steps.getFirst();
        assertThat(calculation.toolName()).isEqualTo("calculator");
        assertThat(calculation.arguments()).isEqualTo(mapper.readTree(CALCULATE).get("arguments"));
        assertThat(calculation.reasoningSummary()).isEqualTo("需要计算");
        assertThat(calculation.execution().functionEntered()).isTrue();
        assertThat(calculation.execution().durationMillis()).isNotNegative();
        assertThat(calculation.execution().result().data().required("value").decimalValue()).isEqualByComparingTo("126");
        assertThat(calculation.endReason()).isNull();
        assertThat(steps.getLast()).isEqualTo(Step.answer(2, "已取得计算结果"));
        assertThat(traces.findByRun("Bob", sessionId, result.runId())).isEmpty();
        assertThat(traces.findByRun("Alice", sessions.createSession("Alice"), result.runId())).isEmpty();
    }

    @Test
    void refusesTheSecondCalculationBeforeDispatch() throws Exception {
        String next = CALCULATE.replace("18 * 7", "1 + 1");
        FakeLlmClient fake = new FakeLlmClient(CALCULATE, next);
        RunResult result = runtime(fake, 1).run("Alice", sessionId, CALCULATION);

        assertThat(fake.snapshots()).hasSize(2);
        assertThat(toolResult(fake.snapshots().getLast(), CALCULATE).at("/data/value").intValue()).isEqualTo(126);
        assertThat(result.errorCode()).isEqualTo("tool_limit_exceeded");
        assertThat(result.receivedToolRequests()).isEqualTo(2);
        assertThat(result.acceptedToolRequests()).isOne();
        assertThat(result.toolExecutions()).isOne();
        ArgumentCaptor<JsonNode> arguments = ArgumentCaptor.forClass(JsonNode.class);
        verify(calculator).execute(arguments.capture(), any());
        assertThat(arguments.getValue().required("expression").textValue()).isEqualTo("18 * 7");
        List<Step> steps = trace(result);
        assertThat(steps).extracting(Step::endReason).containsExactly(null, "tool_limit_exceeded");
        assertThat(steps.getLast().arguments().required("expression").textValue()).isEqualTo("1 + 1");
        assertThat(steps.getLast().execution()).isNull();
        assertThat(sessions.history("Alice", sessionId)).isEmpty();
    }

    @Test
    void zeroLimitAllowsAnAnswerAndRejectsTheFirstToolRequest() {
        FakeLlmClient fake = new FakeLlmClient(ACK, CALCULATE);
        AgentRuntime runtime = runtime(fake, 0);
        RunResult answer = runtime.run("Alice", sessionId, INTERVIEW.content());
        assertSavedTurn(answer);
        assertThat(answer.receivedToolRequests()).isZero();
        RunResult denied = runtime.run("Alice", sessionId, CALCULATION);
        assertThat(denied.errorCode()).isEqualTo("tool_limit_exceeded");
        assertThat(denied.acceptedToolRequests()).isZero();
        assertThat(trace(denied)).extracting(Step::endReason).containsExactly("tool_limit_exceeded");
        assertThat(fake.snapshots()).hasSize(2);
        verify(calculator, never()).execute(any(), any());
        assertSavedTurn(answer);
    }

    @Test
    void passesWeatherThenOneTodoToTheModelInTheSameContext() throws Exception {
        FakeLlmClient fake = new FakeLlmClient(SEARCH_WEATHER, ADD_UMBRELLA, ACK);
        RunResult result = runtime(fake, 2).run("Alice", sessionId, "查上海周五天气并提醒我带伞");
        List<List<ChatMessage>> calls = fake.snapshots();

        assertThat(result.answer()).isEqualTo("记住了。");
        assertThat(calls).extracting(List::size).containsExactly(3, 5, 7);
        assertThat(calls.get(1)).startsWith(calls.getFirst().toArray(ChatMessage[]::new));
        assertThat(calls.get(2)).startsWith(calls.get(1).toArray(ChatMessage[]::new));
        JsonNode weather = toolResult(calls.get(1), SEARCH_WEATHER);
        assertThat(weather.required("status").textValue()).isEqualTo("success");
        assertThat(weather.at("/data/items/0/simulated").booleanValue()).isTrue();
        assertThat(weather.at("/data/items/0/content").textValue()).contains("模拟数据", "雨伞");
        JsonNode saved = toolResult(calls.get(2), ADD_UMBRELLA);
        assertThat(saved.required("status").textValue()).isEqualTo("success");
        assertThat(saved.at("/data/title").textValue()).isEqualTo("带伞");
        assertThat(todos.list("Alice", sessionId)).containsExactly(
                new TodoRepository.Todo(saved.at("/data/todo_id").longValue(), "带伞", false));
        assertThat(result.acceptedToolRequests()).isEqualTo(2);
        assertThat(result.toolExecutions()).isEqualTo(2);
        verify(sessionRepository).find("Alice", sessionId);
        ArgumentCaptor<ExecutionContext> context = ArgumentCaptor.forClass(ExecutionContext.class);
        verify(search).execute(any(), context.capture());
        verify(todo).execute(any(), same(context.getValue()));
        assertThat(context.getValue().runId()).isEqualTo(result.runId());
        assertThat(trace(result)).extracting(Step::toolName).containsExactly("search", "todo", null);
    }

    @Test
    void unknownToolReturnsAReadableErrorAndCanRecover() throws Exception {
        FakeLlmClient fake = new FakeLlmClient(UNKNOWN_TOOL, ACK);
        RunResult result = runtime(fake).run("Alice", sessionId, "查询信息");
        JsonNode error = toolResult(fake.snapshots().get(1), UNKNOWN_TOOL);

        assertThat(error.required("status").textValue()).isEqualTo("error");
        assertThat(error.required("errorCode").textValue()).isEqualTo("unknown_tool");
        assertThat(result.answer()).isEqualTo("记住了。");
        assertThat(result.acceptedToolRequests()).isOne();
        assertThat(result.toolExecutions()).isZero();
        assertThat(trace(result).getFirst().execution().functionEntered()).isFalse();
    }

    @Test
    void schemaFailureConsumesOneRequestWithoutCallingTheCalculator() throws Exception {
        FakeLlmClient fake = new FakeLlmClient(BAD_ARGUMENTS, ACK);
        RunResult result = runtime(fake).run("Alice", sessionId, "计算18");
        JsonNode error = toolResult(fake.snapshots().get(1), BAD_ARGUMENTS);

        assertThat(error.at("/errorCode").textValue()).isEqualTo("schema_validation_failed");
        assertThat(error.required("status").textValue()).isEqualTo("error");
        assertThat(error.required("error").textValue()).isNotBlank();
        assertThat(result.answer()).isEqualTo("记住了。");
        assertThat(result.formatRepairs()).isZero();
        assertThat(result.receivedToolRequests()).isOne();
        assertThat(result.acceptedToolRequests()).isOne();
        assertThat(result.toolExecutions()).isZero();
        assertThat(trace(result).getFirst().execution().functionEntered()).isFalse();
        verify(calculator, never()).execute(any(), any());
    }

    @Test
    void sendsAndStoresTheSameBoundedTodoResult() throws Exception {
        todos.add("Alice", sessionId, "提醒𠮷\n".repeat(800));
        String list = """
                {"type":"tool_call","tool_name":"todo","arguments":{"action":"list"},"reasoning_summary":"查询待办"}
                """;
        FakeLlmClient fake = new FakeLlmClient(list, ACK);
        RunResult result = runtime(fake).run("Alice", sessionId, "列出当前窗口的待办");

        JsonNode bounded = toolResult(fake.snapshots().getLast(), list);
        assertThat(bounded.required("truncated").booleanValue()).isTrue();
        assertThat(bounded.required("data").textValue()).contains("提醒𠮷");
        assertThat(bounded.toString().length()).isLessThanOrEqualTo(2048);
        assertThat(trace(result).getFirst().execution().result()).isEqualTo(mapper.treeToValue(bounded, ToolResult.class));
    }

    @Test
    void consecutiveUnknownAndSchemaErrorsUseTwoCallsThenRejectTheNextTool() throws Exception {
        FakeLlmClient fake = new FakeLlmClient(UNKNOWN_TOOL, BAD_ARGUMENTS, CALCULATE);
        RunResult result = runtime(fake, 2).run("Alice", sessionId, "查询并计算");
        List<List<ChatMessage>> calls = fake.snapshots();

        assertThat(result.errorCode()).isEqualTo("tool_limit_exceeded");
        assertThat(calls).hasSize(3);
        assertThat(calls.get(2)).hasSize(7).startsWith(calls.get(1).toArray(ChatMessage[]::new));
        assertThat(toolResult(calls.get(1), UNKNOWN_TOOL).at("/errorCode").asText()).isEqualTo("unknown_tool");
        assertThat(toolResult(calls.get(2), BAD_ARGUMENTS).at("/errorCode").asText())
                .isEqualTo("schema_validation_failed");
        assertThat(result.receivedToolRequests()).isEqualTo(3);
        assertThat(result.acceptedToolRequests()).isEqualTo(2);
        assertThat(result.toolExecutions()).isZero();
        List<Step> steps = trace(result);
        assertThat(steps).extracting(Step::endReason).containsExactly(null, null, "tool_limit_exceeded");
        assertThat(steps.getFirst().execution().result().errorCode()).isEqualTo("unknown_tool");
        assertThat(steps.get(1).execution().result().errorCode()).isEqualTo("schema_validation_failed");
        assertThat(steps.getLast().execution()).isNull();
        verify(calculator, never()).execute(any(), any());
    }

    @Test
    void toolExceptionIsReturnedToTheModelAndCanRecover() throws Exception {
        jdbc.execute("""
                CREATE TRIGGER fail_todo BEFORE INSERT ON todos WHEN NEW.title = 'trigger failure'
                BEGIN SELECT RAISE(ABORT, 'todo insert failed'); END
                """);
        String failingAdd = """
                {"type":"tool_call","tool_name":"todo","arguments":{"action":"add","title":"trigger failure"},"reasoning_summary":"触发一次写入错误"}
                """;
        FakeLlmClient fake = new FakeLlmClient(failingAdd, ADD_UMBRELLA, ACK);
        RunResult result;
        try {
            result = runtime(fake, 2).run("Alice", sessionId, "记下带伞提醒");
        } finally {
            jdbc.execute("DROP TRIGGER fail_todo");
        }
        JsonNode error = toolResult(fake.snapshots().get(1), failingAdd);

        assertThat(error.at("/errorCode").textValue()).isEqualTo("tool_execution_failed");
        assertThat(error.at("/status").textValue()).isEqualTo("error");
        assertThat(error.at("/error").asText()).isEqualTo("工具执行异常");
        assertThat(toolResult(fake.snapshots().get(2), ADD_UMBRELLA).at("/data/title").textValue()).isEqualTo("带伞");
        assertThat(result.acceptedToolRequests()).isEqualTo(2);
        assertThat(result.toolExecutions()).isEqualTo(2);
        assertThat(todos.list("Alice", sessionId)).extracting(TodoRepository.Todo::title).containsExactly("带伞");
        assertThat(trace(result).getFirst().execution().functionEntered()).isTrue();
        assertThat(result.answer()).isEqualTo("记住了。");
    }

    @Test
    void formatRepairCanFollowAToolEventAndWritesOnlyOneTurn() {
        FakeLlmClient fake = new FakeLlmClient(ADD_UMBRELLA, "{", ACK);
        RunResult result = runtime(fake, 1).run("Alice", sessionId, "记下带伞提醒");

        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).extracting(List::size).containsExactly(3, 5, 6);
        assertThat(calls.getLast()).startsWith(calls.get(1).toArray(ChatMessage[]::new));
        assertThat(calls.getLast().getLast().role()).isEqualTo("system");
        assertThat(calls.getLast().getLast().content()).contains("$", "JSON");
        assertThat(trace(result)).extracting(Step::parseStatus).containsExactly("ok", "error", "ok");
        assertThat(result.formatRepairs()).isOne();
        assertThat(result.toolExecutions()).isOne();
        verify(todo).execute(any(), any());
        assertThat(todos.list("Alice", sessionId)).hasSize(1);
        assertThat(sessions.history("Alice", sessionId)).extracting(StoredMessage::message)
                .containsExactly(new ChatMessage("user", "记下带伞提醒"), REPLY);
    }

    @Test
    void onlyOneRepairIsAllowedAcrossTheWholeRun() {
        FakeLlmClient fake = new FakeLlmClient("{", CALCULATE, "{");
        RunResult result = runtime(fake, 2).run("Alice", sessionId, CALCULATION);

        assertThat(fake.snapshots()).hasSize(3);
        assertThat(result.formatRepairs()).isOne();
        assertThat(result.toolExecutions()).isOne();
        assertThat(result.errorCode()).isEqualTo("output_parse_failed");
        assertThat(trace(result)).extracting(Step::endReason)
                .containsExactly(null, null, "output_parse_failed");
        assertThat(sessions.history("Alice", sessionId)).isEmpty();
    }

    @Test
    void keepsCommittedTodoAndTraceWhenModelTransportFailsAfterTheTool() {
        FakeLlmClient fake = new FakeLlmClient(ADD_UMBRELLA);
        AtomicInteger calls = new AtomicInteger();
        JdbcTemplate independentConnection = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:sqlite:" + directory.resolve("runtime.db")));
        LlmClient timeoutOnSecondCall = messages -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            if (calls.getAndIncrement() == 0) {
                return fake.chat(messages);
            }
            assertThat(independentConnection.queryForObject(
                    "SELECT COUNT(*) FROM todos WHERE user_id = ? AND session_id = ?",
                    Integer.class, "Alice", sessionId)).isOne();
            assertThat(independentConnection.queryForObject("""
                    SELECT COUNT(*) FROM traces t JOIN trace_details d USING (user_id, session_id, run_id, step_number)
                    WHERE t.user_id = ? AND t.session_id = ? AND t.end_reason IS NULL
                      AND d.tool_name = 'todo' AND json_extract(d.result_json, '$.status') = 'success'
                    """, Integer.class, "Alice", sessionId)).isOne();
            throw new ModelTransportException("simulated timeout");
        };
        RunResult result = runtime(timeoutOnSecondCall, 2).run("Alice", sessionId, "记下带伞提醒");

        assertThat(calls.get()).isEqualTo(2);
        assertThat(result.errorCode()).isEqualTo("model_transport_failed");
        assertThat(result.formatRepairs()).isZero();
        assertThat(result.acceptedToolRequests()).isOne();
        assertThat(result.toolExecutions()).isOne();
        assertThat(todos.list("Alice", sessionId)).hasSize(1);
        assertThat(sessions.history("Alice", sessionId)).isEmpty();
        List<Step> steps = trace(result);
        assertThat(steps).hasSize(2);
        assertThat(steps.getFirst().execution().result().status()).isEqualTo("success");
        assertThat(steps.getFirst().execution().result().data().path("title").asText()).isEqualTo("带伞");
        assertThat(steps.getLast()).isEqualTo(new Step(2, "not_parsed", null, "model_transport_failed"));
    }

    @Test
    void springRuntimeCallsModelOutsideTransactionsOnEveryAttempt(@Autowired AgentRuntime runtime,
                                                                  @Autowired ModelConfig model) {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        RunResult result = runtime.run("Alice", sessionId, INTERVIEW.content());
        assertThat(model.fake.snapshots()).hasSize(2);
        verify(sessionRepository, times(1)).find("Alice", sessionId);
        assertSavedTurn(result);
    }

    private List<Step> trace(RunResult result) {
        return traces.findByRun("Alice", sessionId, result.runId());
    }

    /** 按角色和 JSON 来源核对最新的一对事件，避免命中系统提示里的示例。 */
    private JsonNode toolResult(List<ChatMessage> input, String expectedCall) throws Exception {
        ChatMessage request = input.get(input.size() - 2);
        assertThat(request.role()).isEqualTo("assistant");
        JsonNode call = mapper.readTree(request.content());
        assertThat(call).isEqualTo(mapper.readTree(expectedCall));
        assertThat(input.getLast().role()).isEqualTo("tool");
        JsonNode response = mapper.readTree(input.getLast().content());
        assertThat(response.required("type").textValue()).isEqualTo("tool_result");
        assertThat(response.required("tool_name")).isEqualTo(call.required("tool_name"));
        return response.required("result");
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
    void keepsAllElevenUncoveredTurnsInChronologicalOrderWhenTheyFit() {
        for (int i = 1; i <= 11; i++) {
            sessions.saveTurn("Alice", sessionId, "run-" + i, "问题" + i, "答复" + i);
        }
        FakeLlmClient fake = new FakeLlmClient(ACK);
        runtime(fake).run("Alice", sessionId, "继续");

        List<ChatMessage> request = fake.snapshots().getFirst();
        assertThat(request).hasSize(25).startsWith(SYSTEM, toolDefinitionsMessage())
                .endsWith(new ChatMessage("user", "继续"));
        for (int i = 1; i <= 11; i++) {
            assertThat(request.get(2 * i)).isEqualTo(new ChatMessage("user", "问题" + i));
            assertThat(request.get(2 * i + 1)).isEqualTo(new ChatMessage("assistant", "答复" + i));
        }
    }

    @Test
    void rollsBackTheTurnIfTheFinalTraceCannotBeSaved() {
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
