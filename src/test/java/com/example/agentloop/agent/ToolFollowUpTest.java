package com.example.agentloop.agent;

import com.example.agentloop.AgentLoopApplication;
import com.example.agentloop.llm.FakeLlmClient;
import com.example.agentloop.llm.LlmClient;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.repository.TodoRepository;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.repository.TraceRepository.Step;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ToolFollowUpTest {
    private static final String USER = "Alice";
    private static final String CALCULATION = "计算 18 × 7，算好后只回复‘算好了’";
    private static final String FOLLOW_UP = "把刚才的结果加 4，记成一条以‘复核’开头的待办";
    private static final String WEATHER = """
            {"type":"tool_call","tool_name":"search","arguments":{"query":"上海 周五 天气"},"reasoning_summary":"查询模拟天气"}
            """;
    private static final String LIST = """
            {"type":"tool_call","tool_name":"todo","arguments":{"action":"list"},"reasoning_summary":"查询待办"}
            """;

    @TempDir Path directory;
    private ConfigurableApplicationContext context;
    private SessionService sessions;
    private TraceRepository traces;
    private TodoRepository todos;
    private ObjectMapper mapper;

    private AgentRuntime start(LlmClient client, int limit) {
        return start(client, "--agent.runtime.max-tool-calls=" + limit);
    }

    private AgentRuntime start(LlmClient client, String... options) {
        List<String> args = new ArrayList<>(List.of(options));
        args.add("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("follow-up.db"));
        args.add("--logging.level.root=WARN");
        context = new SpringApplicationBuilder(AgentLoopApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("testLlmClient", client))
                .run(args.toArray(String[]::new));
        sessions = context.getBean(SessionService.class);
        traces = context.getBean(TraceRepository.class);
        todos = context.getBean(TodoRepository.class);
        mapper = context.getBean(ObjectMapper.class);
        return context.getBean(AgentRuntime.class);
    }

    @AfterEach
    void closeDatabase() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void recallsTheCalculatorResultExactlyOnceAfterRestart() throws Exception {
        FakeLlmClient original = new FakeLlmClient(calculate("18 * 7"), answer("算好了"));
        AgentRuntime firstRuntime = start(original, 1);
        String a = sessions.createSession(USER);
        String b = sessions.createSession(USER);
        RunResult first = firstRuntime.run(USER, a, CALCULATION);
        assertThat(first.answer()).isEqualTo("算好了");
        context.close();

        FakeLlmClient fake = new FakeLlmClient(calculate("126 + 4"), add("复核 130"), answer("已记录"),
                LIST, answer("暂无待办"));
        AgentRuntime runtime = start(fake, 2);
        RunResult second = runtime.run(USER, a, FOLLOW_UP);
        List<List<ChatMessage>> calls = fake.snapshots();
        List<ChatMessage> recalled = calls.getFirst();
        assertThat(recalled).filteredOn(message -> message.role().equals("tool"))
                .as("首次输入中来自上一轮的工具结果").hasSize(1);
        assertThat(recalled).hasSize(7).startsWith(original.snapshots().getLast().toArray(ChatMessage[]::new))
                .endsWith(new ChatMessage("assistant", "算好了"), new ChatMessage("user", FOLLOW_UP));
        assertThat(recalled.subList(5, 7)).allSatisfy(message -> assertThat(message.content()).doesNotContain("126"));
        JsonNode previous = toolResult(recalled, first, 1, calculate("18 * 7"));
        assertThat(previous.at("/data/value").decimalValue()).isEqualByComparingTo("126");
        assertThat(previous).isEqualTo(mapper.valueToTree(trace(a, first).getFirst().execution().result()));

        assertThat(second.answer()).isEqualTo("已记录");
        assertThat(calls).extracting(List::size).containsExactly(7, 9, 11);
        assertThat(calls.get(1)).startsWith(recalled.toArray(ChatMessage[]::new));
        assertThat(toolResult(calls.get(1), second, 1, calculate("126 + 4")).at("/data/value").decimalValue())
                .isEqualByComparingTo("130");
        assertThat(calls.getLast()).startsWith(calls.get(1).toArray(ChatMessage[]::new));
        assertThat(toolResult(calls.getLast(), second, 2, add("复核 130")).at("/data/title").textValue())
                .isEqualTo("复核 130");
        assertThat(trace(a, second)).extracting(Step::toolName).containsExactly("calculator", "todo", null);
        assertThat(context.getBean(JdbcTemplate.class).queryForList("SELECT title FROM todos", String.class))
                .containsExactly("复核 130");

        sessions.updateSummary(USER, a, "A 的计算摘要", sessions.history(USER, a).get(1).messageId());
        RunResult listed = runtime.run(USER, b, "列出我的待办");
        assertThat(listed.answer()).isEqualTo("暂无待办");
        List<ChatMessage> bInput = fake.snapshots().get(3);
        assertThat(bInput).containsExactly(new ChatMessage("system", SystemPrompt.TEXT),
                new ChatMessage("system", "可用工具：" + context.getBean(ToolRegistry.class).modelDefinitionsJson()),
                new ChatMessage("user", "列出我的待办"));
        List<ChatMessage> bReply = fake.snapshots().getLast();
        assertThat(bReply).hasSize(5).startsWith(bInput.toArray(ChatMessage[]::new));
        assertThat(toolResult(bReply, listed, 1, LIST).at("/data/items")).isEqualTo(mapper.createArrayNode());
        assertThat(todos.list(USER, b)).isEmpty();
        assertThat(todos.list(USER, a)).extracting(TodoRepository.Todo::title).containsExactly("复核 130");
    }

    @Test
    void alternatingWindowsRecallTheirOwnWeatherAndReportTodos() throws Exception {
        String report = "本周完成联调，下周准备发布。已记录待办。";
        FakeLlmClient fake = new FakeLlmClient(
                WEATHER, add("带伞"), answer("记好了"),
                add("提交周报"), answer(report),
                LIST, answer("带伞"),
                LIST, answer("提交周报"));
        AgentRuntime runtime = start(fake);
        assertThat(context.getBean(AgentRuntimeProperties.class)).isEqualTo(new AgentRuntimeProperties(3, 5));
        String a = sessions.createSession(USER);
        String b = sessions.createSession(USER);
        String question = "我刚才记了什么";
        RunResult weather = runtime.run(USER, a, "查上海周五的模拟天气，并记下带伞");
        RunResult weekly = runtime.run(USER, b, "帮我写周报，并记下提交周报");
        RunResult askedA = runtime.run(USER, a, question);
        RunResult askedB = runtime.run(USER, b, question);

        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).extracting(List::size).containsExactly(3, 5, 7, 3, 5, 9, 11, 7, 9);
        assertThat(calls.get(5)).startsWith(calls.get(2).toArray(ChatMessage[]::new))
                .endsWith(new ChatMessage("assistant", "记好了"), new ChatMessage("user", question));
        assertThat(calls.get(7)).startsWith(calls.get(4).toArray(ChatMessage[]::new))
                .endsWith(new ChatMessage("assistant", report), new ChatMessage("user", question));
        JsonNode forecast = toolResult(calls.get(5), weather, 1, WEATHER).at("/data/items/0");
        assertThat(forecast.path("simulated").booleanValue()).isTrue();
        assertThat(forecast.path("content").textValue()).contains("雨伞");
        assertThat(toolResult(calls.get(5), weather, 2, add("带伞")).at("/data/title").textValue()).isEqualTo("带伞");
        assertThat(toolResult(calls.get(7), weekly, 1, add("提交周报")).at("/data/title").textValue()).isEqualTo("提交周报");
        assertThat(trace(a, weather)).extracting(Step::toolName).containsExactly("search", "todo", null);
        assertThat(trace(b, weekly)).extracting(Step::toolName).containsExactly("todo", null);
        assertThat(trace(a, weather)).asString().contains("带伞", "雨伞").doesNotContain("周报");
        assertThat(trace(b, weekly)).asString().contains("提交周报").doesNotContain("带伞", "雨伞");
        assertThat(trace(a, weekly)).isEmpty();
        assertThat(trace(b, weather)).isEmpty();
        assertListedTodo(a, askedA, calls.get(6), "带伞");
        assertListedTodo(b, askedB, calls.get(8), "提交周报");
        assertThat(List.of(calls.get(0), calls.get(1), calls.get(2), calls.get(5), calls.get(6)))
                .allSatisfy(snapshot -> assertThat(snapshot).asString().doesNotContain("周报", "联调"));
        assertThat(List.of(calls.get(3), calls.get(4), calls.get(7), calls.get(8)))
                .allSatisfy(snapshot -> assertThat(snapshot).asString().doesNotContain("带伞", "雨伞", "多云"));
    }

    private void assertListedTodo(String sessionId, RunResult run, List<ChatMessage> input, String title) throws Exception {
        assertThat(run.answer()).isEqualTo(title);
        JsonNode items = toolResult(input, run, 1, LIST).at("/data/items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).path("title").textValue()).isEqualTo(title);
        assertThat(todos.list(USER, sessionId)).containsExactly(
                new TodoRepository.Todo(items.get(0).path("todo_id").longValue(), title, false));
        List<Step> steps = trace(sessionId, run);
        assertThat(steps).extracting(Step::toolName).containsExactly("todo", null);
        assertThat(steps.getFirst().arguments().path("action").textValue()).isEqualTo("list");
        assertThat(steps.getFirst().execution().result().data().path("items")).isEqualTo(items);
        assertThat(steps.getLast().endReason()).isEqualTo("final");
    }

    @Test
    void oneRuntimeKeepsToolBudgetsAndEventsLocalWhileAWaitsForItsAnswer() throws Exception {
        String markerA = "A-蓝莓";
        String markerB = "B-柠檬";
        FakeLlmClient fakeA = new FakeLlmClient(add(markerA), answer(markerA));
        FakeLlmClient fakeB = new FakeLlmClient(add(markerB), answer(markerB));
        CountDownLatch waitingForAnswer = new CountDownLatch(1);
        CountDownLatch resumeA = new CountDownLatch(1);
        LlmClient client = messages -> {
            if (messages.contains(new ChatMessage("user", markerA))) {
                if (messages.getLast().role().equals("tool")) {
                    waitingForAnswer.countDown();
                    // 在进入 Fake 的 synchronized chat 之前让 A 暂停。
                    try {
                        assertThat(resumeA.await(10, TimeUnit.SECONDS)).as("等待 B 完成").isTrue();
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("A 的等待被中断", error);
                    }
                }
                return fakeA.chat(messages);
            }
            assertThat(messages).contains(new ChatMessage("user", markerB));
            return fakeB.chat(messages);
        };
        AgentRuntime runtime = start(client, 1);
        String a = sessions.createSession(USER);
        String b = sessions.createSession(USER);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var pendingA = pool.submit(() -> runtime.run(USER, a, markerA));
            RunResult resultB;
            try {
                assertThat(waitingForAnswer.await(5, TimeUnit.SECONDS)).as("A 已收到工具结果").isTrue();
                assertThat(todos.list(USER, a)).extracting(TodoRepository.Todo::title).containsExactly(markerA);
                assertThat(sessions.history(USER, a)).isEmpty();
                resultB = pool.submit(() -> runtime.run(USER, b, markerB)).get(5, TimeUnit.SECONDS);
                assertThat(resultB.answer()).isEqualTo(markerB);
                assertThat(pendingA.isDone()).isFalse();
            } finally {
                resumeA.countDown();
            }
            RunResult resultA = pendingA.get(5, TimeUnit.SECONDS);
            assertThat(resultA.runId()).isNotEqualTo(resultB.runId());
            assertSingleAdd(a, resultA, fakeA, markerA, markerB);
            assertSingleAdd(b, resultB, fakeB, markerB, markerA);
        }
    }

    private void assertSingleAdd(String sessionId, RunResult run, FakeLlmClient fake, String own, String other)
            throws Exception {
        assertThat(run.answer()).isEqualTo(own);
        assertThat(run.receivedToolRequests()).isOne();
        assertThat(run.acceptedToolRequests()).isOne();
        assertThat(run.toolExecutions()).isOne();
        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).extracting(List::size).containsExactly(3, 5);
        assertThat(calls).allSatisfy(snapshot -> assertThat(snapshot).asString().contains(own).doesNotContain(other));
        assertThat(toolResult(calls.getLast(), run, 1, add(own)).at("/data/title").textValue()).isEqualTo(own);
        List<Step> steps = trace(sessionId, run);
        assertThat(steps).extracting(Step::toolName).containsExactly("todo", null);
        assertThat(steps).asString().contains(own).doesNotContain(other);
        assertThat(steps.getFirst().execution().result().status()).isEqualTo("success");
        assertThat(steps.getLast().endReason()).isEqualTo("final");
        assertThat(todos.list(USER, sessionId)).extracting(TodoRepository.Todo::title).containsExactly(own);
    }

    @Test
    void replaysOnlyUncoveredCompletedTurnsWithTheirOriginalBoundedResults() throws Exception {
        FakeLlmClient fake = new FakeLlmClient(
                calculate("8 * 8"), answer("已归档"),
                calculate("1 / 0"), answer("除数不能为零"),
                calculate("5 * 9"), "{", "{",
                LIST, answer("已列出"),
                answer("收到"));
        AgentRuntime runtime = start(fake, 1);
        String a = sessions.createSession(USER);
        runtime.run(USER, a, "旧计算");
        sessions.updateSummary(USER, a, "已处理旧计算", sessions.history(USER, a).getLast().messageId());
        RunResult division = runtime.run(USER, a, "试算除零");
        RunResult failed = runtime.run(USER, a, "中途失败的计算");
        assertThat(failed.errorCode()).isEqualTo("output_parse_failed");
        assertThat(trace(a, failed).getFirst().execution().result().data().path("value").intValue()).isEqualTo(45);

        var todo = todos.add(USER, a, "检查完成状态");
        todos.add(USER, a, "超长待办𠮷\n".repeat(600));
        RunResult listed = runtime.run(USER, a, "列出待办");
        List<ChatMessage> beforeAnswer = fake.snapshots().getLast();
        JsonNode bounded = toolResult(beforeAnswer, listed, 1, LIST);
        assertThat(bounded.required("truncated").booleanValue()).isTrue();
        assertThat(bounded.required("data").textValue()).contains("检查完成状态", "\"completed\":false");
        assertThat(bounded.toString().length()).isLessThanOrEqualTo(2048);
        assertThat(todos.complete(USER, a, todo.todoId())).isOne();
        assertThat(todos.isCompleted(USER, a, todo.todoId())).isTrue();

        runtime.run(USER, a, "继续");
        List<ChatMessage> recalled = fake.snapshots().getLast();
        assertThat(recalled).hasSize(12).startsWith(beforeAnswer.toArray(ChatMessage[]::new))
                .endsWith(new ChatMessage("assistant", "已列出"), new ChatMessage("user", "继续"));
        assertThat(recalled.get(2)).isEqualTo(new ChatMessage("system", "会话摘要：已处理旧计算"));
        assertThat(recalled.get(3)).isEqualTo(new ChatMessage("user", "试算除零"));
        assertThat(toolResult(recalled, division, 1, calculate("1 / 0")).path("errorCode").textValue())
                .isEqualTo("invalid_expression");
        assertThat(recalled.get(6)).isEqualTo(new ChatMessage("assistant", "除数不能为零"));
        assertThat(recalled.get(7)).isEqualTo(new ChatMessage("user", "列出待办"));
        assertThat(toolResult(recalled, listed, 1, LIST)).isEqualTo(bounded);
    }

    private List<Step> trace(String sessionId, RunResult run) {
        return traces.findByRun(USER, sessionId, run.runId());
    }

    private JsonNode toolResult(List<ChatMessage> input, RunResult run, int step, String expectedCall) throws Exception {
        JsonNode source = mapper.createObjectNode().put("run_id", run.runId()).put("step_number", step);
        List<ChatMessage> pair = input.stream().filter(message -> source.equals(message.metadata())).toList();
        assertThat(pair).extracting(ChatMessage::role).containsExactly("assistant", "tool");
        assertThat(input).containsSequence(pair.getFirst(), pair.getLast());
        JsonNode call = mapper.readTree(pair.getFirst().content());
        assertThat(call).isEqualTo(mapper.readTree(expectedCall));
        JsonNode body = mapper.readTree(pair.getLast().content());
        assertThat(body.required("type").textValue()).isEqualTo("tool_result");
        assertThat(body.required("tool_name")).isEqualTo(call.required("tool_name"));
        return body.required("result");
    }

    private static String calculate(String expression) {
        return """
                {"type":"tool_call","tool_name":"calculator","arguments":{"expression":"%s"},"reasoning_summary":"计算"}
                """.formatted(expression);
    }

    private static String add(String title) {
        return """
                {"type":"tool_call","tool_name":"todo","arguments":{"action":"add","title":"%s"},"reasoning_summary":"记录待办"}
                """.formatted(title);
    }

    private static String answer(String text) {
        return """
                {"type":"final","answer":"%s","reasoning_summary":"完成请求"}
                """.formatted(text);
    }
}
