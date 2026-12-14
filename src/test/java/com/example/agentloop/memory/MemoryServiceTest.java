package com.example.agentloop.memory;

import com.example.agentloop.AgentLoopApplication;
import com.example.agentloop.agent.AgentRuntime;
import com.example.agentloop.agent.RunResult;
import com.example.agentloop.agent.SystemPrompt;
import com.example.agentloop.llm.FakeLlmClient;
import com.example.agentloop.llm.LlmClient;
import com.example.agentloop.llm.ModelTransportException;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.session.Session;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.session.StoredMessage;
import com.example.agentloop.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryServiceTest {
    private static final String USER = "演示用户";
    private static final int BUDGET = 1950;
    private static final String CALCULATE = """
            {"type":"tool_call","tool_name":"calculator","arguments":{"expression":"18 * 7"},"reasoning_summary":"计算总数"}
            """;
    private static final String SUMMARY = "项目甲周五交付，已确认共126件，待复核。";

    @TempDir Path directory;
    private ConfigurableApplicationContext spring;
    private SessionService sessions;
    private AgentRuntime runtime;
    private JdbcTemplate jdbc;
    private ChatMessage system;
    private ChatMessage definitions;
    private String a;

    private void start(LlmClient client, String... options) {
        LlmClient checked = messages -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return client.chat(messages);
        };
        List<String> args = new ArrayList<>(List.of(options));
        args.add("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("memory.db"));
        args.add("--agent.memory.context-budget-code-points=" + BUDGET);
        args.add("--logging.level.root=WARN");
        spring = new SpringApplicationBuilder(AgentLoopApplication.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("testLlmClient", checked))
                .run(args.toArray(String[]::new));
        sessions = spring.getBean(SessionService.class);
        runtime = spring.getBean(AgentRuntime.class);
        jdbc = spring.getBean(JdbcTemplate.class);
        system = new ChatMessage("system", SystemPrompt.TEXT);
        definitions = new ChatMessage("system", "可用工具：" + spring.getBean(ToolRegistry.class).modelDefinitionsJson());
        a = sessions.createSession(USER);
    }

    @AfterEach
    void close() {
        if (spring != null) {
            spring.close();
        }
    }

    @Test
    void includesSupplementaryCharactersAtTheExactBudgetWithoutCompression() {
        FakeLlmClient fake = new FakeLlmClient(answer("收到"));
        start(fake);
        List<StoredMessage> history = seed(a, "短消息");
        List<ChatMessage> turns = messages(history, 0, 3);
        int room = BUDGET - size(List.of(system, definitions)) - size(turns);
        String input = "𠮷".repeat(room);
        RunResult result = runtime.run(USER, a, input);

        assertThat(result.answer()).isEqualTo("收到");
        assertThat(fake.snapshots()).singleElement().satisfies(request -> {
            assertThat(request).startsWith(system, definitions).endsWith(new ChatMessage("user", input));
            assertThat(request.subList(2, request.size() - 1)).isEqualTo(turns);
            assertThat(size(request)).isEqualTo(BUDGET);
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_calls", Integer.class)).isZero();
    }

    @Test
    void compressesOldToolResultsAndKeepsTwoRecentTurns() {
        FakeLlmClient fake = new FakeLlmClient(CALCULATE, answer("算好了"), answer(SUMMARY), answer("周五交付"));
        start(fake);
        RunResult calculation = runtime.run(USER, a, "项目甲每箱18件，共7箱，帮我算总数");
        assertThat(calculation.answer()).isEqualTo("算好了");
        sessions.saveTurn(USER, a, "deadline", "已确定周五交付项目甲，记得复核。", "已记下交付日期和复核任务。");
        sessions.saveTurn(USER, a, "recent-1", "先准备清单。", "好的。");
        sessions.saveTurn(USER, a, "recent-2", "清单用表格。", "已确认。");
        List<StoredMessage> original = sessions.history(USER, a);
        String input = "哪天交付？";
        RunResult result = runtime.run(USER, a, input);

        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).hasSize(4);
        List<ChatMessage> compression = calls.get(2);
        assertThat(compression.getFirst().role()).isEqualTo("system");
        assertThat(compression.getFirst().content()).contains("final", "用户目标", "已确认信息", "未完成事项", "工具结果");
        assertThat(compression.getLast().role()).isEqualTo("user");
        assertThat(compression.subList(1, compression.size() - 1)).containsExactly(
                original.getFirst().message(), calls.get(1).get(3), calls.get(1).get(4), original.get(1).message(),
                original.get(2).message(), original.get(3).message());
        assertThat(compression.get(3).role()).isEqualTo("tool");
        assertThat(compression.get(3).content()).contains("\"value\":126");
        assertThat(calls.getLast()).containsExactly(system, definitions, summary(SUMMARY),
                original.get(4).message(), original.get(5).message(), original.get(6).message(), original.get(7).message(),
                new ChatMessage("user", input));
        int after = size(calls.getLast());
        int first = size(compression.subList(1, 5));
        int second = size(compression.subList(5, 7));
        int summarySize = size(List.of(calls.getLast().get(2)));
        int before = after - summarySize + first + second;
        assertThat(before).isGreaterThan(BUDGET);
        assertThat(after).isLessThanOrEqualTo(BUDGET);
        System.out.printf("决策预算 %d 码点，压缩前 %d，压缩后 %d。系统 %d，工具定义 %d，第 1 至 4 轮 %d/%d/%d/%d，当前输入 %d，摘要段 %d，摘要请求 %d。%n",
                BUDGET, before, after, size(List.of(system)), size(List.of(definitions)), first, second,
                size(messages(original, 2, 3)), size(messages(original, 3, 4)), size(List.of(calls.getLast().getLast())),
                summarySize, size(compression));
        assertThat(result.answer()).isEqualTo("周五交付");
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, SUMMARY, original.get(3).messageId()));
        assertThat(sessions.history(USER, a)).hasSize(10).startsWith(original.toArray(StoredMessage[]::new));
        assertThat(jdbc.queryForObject("""
                SELECT input_code_points FROM memory_calls
                WHERE user_id = ? AND session_id = ? AND run_id = ? AND status = 'success'
                  AND covered_through_message_id = ?
                """, Integer.class, USER, a, result.runId(), original.get(3).messageId())).isEqualTo(size(compression));
        assertThat(spring.getBean(TraceRepository.class).findByRun(USER, a, result.runId()))
                .containsExactly(TraceRepository.Step.answer(1, "已处理"));
    }

    @Test
    void consecutiveRequestsMergeThePreviousSummaryAndOnlyTheNextWholePrefix() {
        String firstReply = "第一答" + "好".repeat(60);
        FakeLlmClient fake = new FakeLlmClient(answer("首轮摘要"), answer(firstReply), answer("合并摘要"), answer("第二答"));
        start(fake, "--agent.memory.max-summary-request-code-points=430");
        sessions.saveTurn(USER, a, "one", "甲".repeat(178), "答一");
        sessions.saveTurn(USER, a, "two", "乙".repeat(178), "答二");
        sessions.saveTurn(USER, a, "three", "丙".repeat(68), "答三");
        sessions.saveTurn(USER, a, "four", "丁问", "丁答");
        List<StoredMessage> original = sessions.history(USER, a);

        RunResult first = runtime.run(USER, a, "第一问");
        assertThat(first.answer()).isEqualTo(firstReply);
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, "首轮摘要", original.get(1).messageId()));
        RunResult second = runtime.run(USER, a, "第二问");
        assertThat(second.answer()).isEqualTo("第二答");
        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).hasSize(4);
        assertThat(summarySources(calls.get(0))).isEqualTo(messages(original, 0, 1));
        assertThat(calls.get(1)).startsWith(system, definitions, summary("首轮摘要"));
        assertThat(calls.get(1).subList(3, 9)).isEqualTo(messages(original, 1, 4));
        assertThat(summarySources(calls.get(2))).containsExactly(new ChatMessage("user", "此前摘要：首轮摘要"),
                original.get(2).message(), original.get(3).message());
        assertThat(calls.get(3)).containsExactly(system, definitions, summary("合并摘要"),
                original.get(4).message(), original.get(5).message(), original.get(6).message(), original.get(7).message(),
                new ChatMessage("user", "第一问"), new ChatMessage("assistant", firstReply), new ChatMessage("user", "第二问"));
        assertThat(size(calls.get(0))).isLessThanOrEqualTo(430);
        assertThat(size(calls.get(2))).isLessThanOrEqualTo(430);
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, "合并摘要", original.get(3).messageId()));
        assertThat(sessions.history(USER, a)).hasSize(12).startsWith(original.toArray(StoredMessage[]::new));
        assertThat(jdbc.queryForList("SELECT covered_through_message_id FROM memory_calls ORDER BY covered_through_message_id",
                Long.class)).containsExactly(original.get(1).messageId(), original.get(3).messageId());
    }

    static Stream<Arguments> badSummaries() {
        return Stream.of(Arguments.of("{", "summary_parse_failed"),
                Arguments.of(CALCULATE, "summary_not_final"),
                Arguments.of(answer("𠮷".repeat(9)), "summary_too_long"),
                Arguments.of("超时", "summary_transport_failed"));
    }

    @ParameterizedTest
    @MethodSource("badSummaries")
    void failedSummaryKeepsBothFieldsAndRetriesFromTheSamePointNextRun(String response, String error) {
        String next = "𠮷".repeat(8);
        FakeLlmClient fake = new FakeLlmClient(response, answer(next), answer("完成"));
        start(messages -> {
            String raw = fake.chat(messages);
            if (raw.equals("超时")) {
                throw new ModelTransportException("模拟超时");
            }
            return raw;
        }, "--agent.memory.max-summary-code-points=8");
        sessions.saveTurn(USER, a, "covered", "已归档的原文", "旧答复");
        sessions.updateSummary(USER, a, "旧摘要", sessions.history(USER, a).getLast().messageId());
        Session previous = sessions.requireOwned(USER, a);
        List<StoredMessage> history = seed(a, "待压缩".repeat(110));

        RunResult failed = runtime.run(USER, a, "继续");
        assertThat(failed.errorCode()).isEqualTo("context_too_long");
        assertThat(failed.toolExecutions()).isZero();
        assertThat(failed.formatRepairs()).isZero();
        assertThat(fake.snapshots()).hasSize(1);
        assertThat(summarySources(fake.snapshots().getFirst())).containsExactly(new ChatMessage("user", "此前摘要：旧摘要"),
                history.get(2).message(), history.get(3).message());
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(previous);
        assertThat(sessions.history(USER, a)).isEqualTo(history);
        assertThat(jdbc.queryForObject("""
                SELECT error_code FROM memory_calls WHERE run_id = ? AND status = 'error'
                  AND covered_through_message_id IS NULL
                """, String.class, failed.runId())).isEqualTo(error);
        assertThat(spring.getBean(TraceRepository.class).findByRun(USER, a, failed.runId()))
                .containsExactly(new TraceRepository.Step(1, "not_parsed", null, "context_too_long"));

        RunResult retried = runtime.run(USER, a, "再试");
        assertThat(retried.answer()).isEqualTo("完成");
        assertThat(fake.snapshots()).hasSize(3);
        assertThat(fake.snapshots().get(1)).isEqualTo(fake.snapshots().getFirst());
        assertThat(fake.snapshots().getLast()).startsWith(system, definitions, summary(next));
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, next, history.get(3).messageId()));
        assertThat(jdbc.queryForObject("SELECT summary_code_points FROM memory_calls WHERE run_id = ?",
                Integer.class, retried.runId())).isEqualTo(8);
    }

    @Test
    void windowsWithMatchingRunIdsCompressIndependentlyAndRespectConfiguredRetention() {
        FakeLlmClient fake = new FakeLlmClient(answer("甲摘要"), answer("甲答"), answer("乙摘要"), answer("乙答"));
        start(fake, "--agent.memory.retained-turns=1");
        String b = sessions.createSession(USER);
        List<StoredMessage> first = seed(a, "甲".repeat(320));
        List<StoredMessage> second = seed(b, "乙".repeat(320));

        assertThat(runtime.run(USER, a, "询问甲").answer()).isEqualTo("甲答");
        assertThat(sessions.requireOwned(USER, b)).isEqualTo(new Session(USER, b, "", 0));
        assertThat(runtime.run(USER, b, "询问乙").answer()).isEqualTo("乙答");
        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).hasSize(4);
        assertThat(summarySources(calls.get(0))).isEqualTo(messages(first, 0, 2));
        assertThat(summarySources(calls.get(2))).isEqualTo(messages(second, 0, 2));
        assertThat(calls.get(1)).containsExactly(system, definitions, summary("甲摘要"),
                first.get(4).message(), first.get(5).message(), new ChatMessage("user", "询问甲"));
        assertThat(calls.get(3)).containsExactly(system, definitions, summary("乙摘要"),
                second.get(4).message(), second.get(5).message(), new ChatMessage("user", "询问乙"));
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, "甲摘要", first.get(3).messageId()));
        assertThat(sessions.requireOwned(USER, b)).isEqualTo(new Session(USER, b, "乙摘要", second.get(3).messageId()));
    }

    @Test
    void newToolPairTriggersCompressionBeforeTheSecondDecision() {
        FakeLlmClient fake = new FakeLlmClient(CALCULATE, answer("旧记录"), answer("算好了"));
        start(fake);
        List<StoredMessage> history = seed(a, "先".repeat(200));
        RunResult result = runtime.run(USER, a, "算总数");

        assertThat(result.answer()).isEqualTo("算好了");
        assertThat(result.toolExecutions()).isOne();
        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).hasSize(3);
        assertThat(size(calls.getFirst())).isLessThanOrEqualTo(BUDGET);
        assertThat(summarySources(calls.get(1))).isEqualTo(messages(history, 0, 1));
        List<ChatMessage> decision = calls.getLast();
        assertThat(decision).hasSize(10).startsWith(system, definitions, summary("旧记录"),
                history.get(2).message(), history.get(3).message(), history.get(4).message(), history.get(5).message(),
                new ChatMessage("user", "算总数"));
        assertThat(decision.get(8).role()).isEqualTo("assistant");
        assertThat(decision.getLast().role()).isEqualTo("tool");
        assertThat(decision.getLast().metadata().path("run_id").textValue()).isEqualTo(result.runId());
        assertThat(decision.getLast().content()).contains("\"value\":126");
        assertThat(size(decision)).isLessThanOrEqualTo(BUDGET);
        assertThat(spring.getBean(TraceRepository.class).findByRun(USER, a, result.runId()))
                .extracting(TraceRepository.Step::number).containsExactly(1, 2);
    }

    @Test
    void aSecondOverflowAfterAToolStopsBeforeAnotherSummaryOrDecision() {
        FakeLlmClient fake = new FakeLlmClient(answer("首轮摘要"), CALCULATE);
        start(fake, "--agent.memory.max-summary-request-code-points=430");
        sessions.saveTurn(USER, a, "first", "甲".repeat(180), "已知");
        List<StoredMessage> original = seed(a, "乙".repeat(180));
        RunResult result = runtime.run(USER, a, "算总数");

        assertThat(result.errorCode()).isEqualTo("context_too_long");
        assertThat(result.toolExecutions()).isOne();
        assertThat(fake.snapshots()).hasSize(2);
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, "首轮摘要", original.get(1).messageId()));
        assertThat(sessions.history(USER, a)).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_calls", Integer.class)).isOne();
        assertThat(spring.getBean(TraceRepository.class).findByRun(USER, a, result.runId()))
                .extracting(TraceRepository.Step::endReason).containsExactly(null, "context_too_long");
    }

    @Test
    void staleSummaryCannotOverwriteAnotherRequestsProgressDuringModelCall() {
        FakeLlmClient fake = new FakeLlmClient(answer("迟到的摘要"));
        start(messages -> {
            long firstAnswer = sessions.history(USER, a).get(1).messageId();
            sessions.updateSummary(USER, a, "先提交的摘要", firstAnswer);
            return fake.chat(messages);
        });
        sessions.saveTurn(USER, a, "first", "甲".repeat(180), "已知");
        List<StoredMessage> original = seed(a, "乙".repeat(180));

        RunResult result = runtime.run(USER, a, "继续");

        assertThat(result.errorCode()).isEqualTo("context_too_long");
        assertThat(summarySources(fake.snapshots().getFirst())).isEqualTo(messages(original, 0, 2));
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, "先提交的摘要", original.get(1).messageId()));
        assertThat(jdbc.queryForObject("SELECT error_code FROM memory_calls WHERE run_id = ?", String.class, result.runId()))
                .isEqualTo("summary_conflict");
    }

    @Test
    void rollsBackSummaryAndCoverageTogetherWhenTheMemoryRecordCannotCommit() {
        FakeLlmClient fake = new FakeLlmClient(answer("摘要不应保存"));
        start(fake);
        sessions.saveTurn(USER, a, "archived", "已归档", "确认");
        sessions.updateSummary(USER, a, "旧摘要", sessions.history(USER, a).getLast().messageId());
        Session previous = sessions.requireOwned(USER, a);
        List<StoredMessage> history = seed(a, "待压缩".repeat(110));
        jdbc.execute("""
                CREATE TRIGGER fail_memory_record BEFORE INSERT ON memory_calls
                WHEN NEW.status = 'success' AND EXISTS (
                    SELECT 1 FROM sessions WHERE user_id = NEW.user_id AND session_id = NEW.session_id
                      AND summary = '摘要不应保存' AND summary_through_message_id = NEW.covered_through_message_id
                )
                BEGIN SELECT RAISE(ABORT, 'memory record failed'); END
                """);

        RunResult result = runtime.run(USER, a, "继续");
        assertThat(result.errorCode()).isEqualTo("context_too_long");
        assertThat(fake.snapshots()).hasSize(1);
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(previous);
        assertThat(sessions.history(USER, a)).isEqualTo(history);
        assertThat(jdbc.queryForObject("SELECT error_code FROM memory_calls WHERE run_id = ?", String.class, result.runId()))
                .isEqualTo("summary_persistence_failed");
        assertThat(spring.getBean(TraceRepository.class).findByRun(USER, a, result.runId()))
                .extracting(TraceRepository.Step::endReason).containsExactly("context_too_long");
    }

    @Test
    void formatCorrectionCountsTowardsTheBudgetAndStaysInTheDecision() {
        FakeLlmClient fake = new FakeLlmClient("{", answer("历史摘要"), answer("已修正"));
        start(fake);
        List<StoredMessage> history = seed(a, "甲".repeat(280));
        RunResult result = runtime.run(USER, a, "请继续");

        assertThat(result.answer()).isEqualTo("已修正");
        assertThat(result.formatRepairs()).isOne();
        List<List<ChatMessage>> calls = fake.snapshots();
        assertThat(calls).hasSize(3);
        assertThat(summarySources(calls.get(1))).isEqualTo(messages(history, 0, 1));
        ChatMessage correction = calls.getLast().getLast();
        assertThat(correction.role()).isEqualTo("system");
        assertThat(correction.content()).contains("请修正", "$", "JSON");
        assertThat(size(calls.getFirst()) + size(List.of(correction))).isGreaterThan(BUDGET);
        assertThat(calls.getLast()).containsExactly(system, definitions, summary("历史摘要"),
                history.get(2).message(), history.get(3).message(), history.get(4).message(), history.get(5).message(),
                new ChatMessage("user", "请继续"), correction);
        assertThat(size(calls.getLast())).isLessThanOrEqualTo(BUDGET);
    }

    @Test
    void successfulSummaryThatStillExceedsTheBudgetStopsBeforeTheDecision() {
        FakeLlmClient fake = new FakeLlmClient(answer("已压缩"));
        start(fake, "--agent.memory.max-summary-request-code-points=430");
        sessions.saveTurn(USER, a, "first", "甲".repeat(180), "已知");
        List<StoredMessage> original = seed(a, "乙".repeat(320));

        RunResult result = runtime.run(USER, a, "继续");

        assertThat(result.errorCode()).isEqualTo("context_too_long");
        assertThat(fake.snapshots()).hasSize(1);
        assertThat(summarySources(fake.snapshots().getFirst())).isEqualTo(messages(original, 0, 1));
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, "已压缩", original.get(1).messageId()));
        assertThat(sessions.history(USER, a)).isEqualTo(original);
    }

    @Test
    void neverSkipsAnOversizedFirstTurnToSummarizeASmallerOne() {
        FakeLlmClient fake = new FakeLlmClient();
        start(fake, "--agent.memory.max-summary-request-code-points=300");
        sessions.saveTurn(USER, a, "first", "过长".repeat(160), "完成");
        List<StoredMessage> original = seed(a, "小轮次");

        assertThat(runtime.run(USER, a, "继续").errorCode()).isEqualTo("context_too_long");
        assertThat(fake.snapshots()).isEmpty();
        assertThat(sessions.requireOwned(USER, a)).isEqualTo(new Session(USER, a, "", 0));
        assertThat(sessions.history(USER, a)).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memory_calls", Integer.class)).isZero();
    }

    private List<StoredMessage> seed(String sessionId, String old) {
        String marker = old.substring(0, 1);
        sessions.saveTurn(USER, sessionId, "old", old, "记下了");
        sessions.saveTurn(USER, sessionId, "recent-1", marker + "近一", "好");
        sessions.saveTurn(USER, sessionId, "recent-2", marker + "近二", "行");
        return sessions.history(USER, sessionId);
    }

    private static List<ChatMessage> summarySources(List<ChatMessage> request) {
        assertThat(request.getFirst().content()).contains("只返回一个 final JSON");
        assertThat(request.getLast().content()).contains("合并以上记录");
        return request.subList(1, request.size() - 1);
    }

    private static ChatMessage summary(String text) {
        return new ChatMessage("system", "会话摘要：" + text);
    }

    private static List<ChatMessage> messages(List<StoredMessage> history, int fromTurn, int toTurn) {
        return history.subList(2 * fromTurn, 2 * toTurn).stream().map(StoredMessage::message).toList();
    }

    private static int size(List<ChatMessage> messages) {
        return messages.stream().map(ChatMessage::content).mapToInt(text -> text.codePointCount(0, text.length())).sum();
    }

    private static String answer(String text) {
        return """
                {"type":"final","answer":"%s","reasoning_summary":"已处理"}
                """.formatted(text);
    }
}
