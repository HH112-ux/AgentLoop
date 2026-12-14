package com.example.agentloop.llm;

import com.example.agentloop.AgentLoopApplication;
import com.example.agentloop.agent.AgentRuntime;
import com.example.agentloop.agent.RunResult;
import com.example.agentloop.agent.SystemPrompt;
import com.example.agentloop.model.ChatMessage;
import com.example.agentloop.repository.TraceRepository;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpenAiCompatibleClientTest {
    private static final String BASE_URL = "https://example.invalid/gateway/v1";
    private static final String MODEL = "example-model";
    private static final String KEY = "placeholder-api-key";
    private static final String CALCULATE = """
            {"type":"tool_call","tool_name":"calculator","arguments":{"expression":"18 * 7"},"reasoning_summary":"计算乘积"}
            """;
    private static final String DONE = """
            {"type":"final","answer":"算好了","reasoning_summary":"计算完成"}
            """;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> requests = new ArrayList<>();
    private ConfigurableApplicationContext context;
    private MockRestServiceServer server;
    private LlmClient client;

    @BeforeAll
    void start(@TempDir Path directory) {
        RestClient.Builder builder = spy(RestClient.builder());
        // 生产配置先设置带超时的请求工厂，在同一个 builder 构建前再换成模拟 HTTP。
        doAnswer(invocation -> {
            server = MockRestServiceServer.bindTo(builder).build();
            return invocation.callRealMethod();
        }).when(builder).build();
        context = new SpringApplicationBuilder(AgentLoopApplication.class)
                .web(WebApplicationType.NONE).bannerMode(Banner.Mode.OFF).logStartupInfo(false)
                .initializers(ctx -> {
                    String name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
                    ctx.getEnvironment().getPropertySources().replace(name, new SystemEnvironmentPropertySource(name,
                            Map.of("LLM_ENABLED", "true", "LLM_BASE_URL", BASE_URL + "/", "LLM_MODEL", MODEL,
                                    "LLM_API_KEY", KEY)));
                    ctx.getBeanFactory().registerSingleton("testRestClientBuilder", builder);
                })
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("chat.db"),
                        "--agent.runtime.max-tool-calls=1", "--logging.level.root=WARN");
        assertThat(context.getBeansOfType(LlmClient.class)).containsOnlyKeys("openAiCompatibleClient");
        client = context.getBean(LlmClient.class);
    }

    @AfterAll
    void close() {
        if (context != null) {
            context.close();
        }
    }

    @BeforeEach
    void resetRequests() {
        server.reset();
        requests.clear();
    }

    private void expect(ResponseCreator response) {
        server.expect(requestTo(BASE_URL + "/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(request -> requests.add(mapper.readTree(((MockClientHttpRequest) request).getBodyAsBytes())))
                .andRespond(response);
    }

    private void reply(String raw) {
        ObjectNode response = mapper.createObjectNode();
        response.putArray("choices").addObject().putObject("message").put("content", raw);
        expect(withSuccess(response.toString(), APPLICATION_JSON));
    }

    @Test
    void sendsTheCalculationInTheSecondRequestAndReplaysItFromSQLite() throws Exception {
        reply(CALCULATE);
        reply(DONE);
        reply("""
                {"type":"final","answer":"126","reasoning_summary":"读取已有结果"}
                """);
        reply("""
                {"type":"final","answer":"没有之前的结果","reasoning_summary":"当前窗口没有记录"}
                """);
        String input = "计算 18 × 7，算好后只回复‘算好了’";
        String followUp = "刚才的结果是多少？";
        String session = context.getBean(SessionService.class).createSession("Alice");
        String other = context.getBean(SessionService.class).createSession("Alice");
        AgentRuntime runtime = context.getBean(AgentRuntime.class);
        RunResult first = runtime.run("Alice", session, input);
        assertThat(first.answer()).isEqualTo("算好了");
        assertThat(first.toolExecutions()).isOne();
        assertThat(requests).hasSize(2);
        RunResult next = runtime.run("Alice", session, followUp);
        assertThat(next.answer()).isEqualTo("126");
        assertThat(next.toolExecutions()).isZero();
        assertThat(runtime.run("Alice", other, followUp).answer()).isEqualTo("没有之前的结果");
        server.verify();

        String definitions = "可用工具：" + context.getBean(ToolRegistry.class).modelDefinitionsJson();
        assertThat(requests).hasSize(4).allSatisfy(request -> {
            assertThat(request.required("model").textValue()).isEqualTo(MODEL);
            assertThat(request.required("stream")).isEqualTo(mapper.getNodeFactory().booleanNode(false));
            assertThat(request.has("tools")).isFalse();
            assertThat(request.toString()).doesNotContain(KEY, session, other, "Alice");
        });
        JsonNode initial = requests.get(0).required("messages");
        assertThat(initial).containsExactly(message("system", SystemPrompt.TEXT),
                message("system", definitions), message("user", input));
        JsonNode second = requests.get(1).required("messages");
        assertThat(second).hasSize(5).startsWith(initial.get(0), initial.get(1), initial.get(2));
        JsonNode call = mapper.readTree(second.get(3).required("content").textValue());
        JsonNode result = mapper.readTree(second.get(4).required("content").textValue());
        assertThat(second.get(3)).isEqualTo(message("assistant", call.toString()));
        assertThat(second.get(4)).isEqualTo(message("user", result.toString()));
        assertThat(call.required("type").textValue()).isEqualTo("tool_call");
        assertThat(call.required("tool_name").textValue()).isEqualTo("calculator");
        assertThat(call.at("/arguments/expression").textValue()).isEqualTo("18 * 7");
        assertThat(result.required("type").textValue()).isEqualTo("tool_result");
        assertThat(result.required("tool_name").textValue()).isEqualTo("calculator");
        assertThat(result.at("/result/status").textValue()).isEqualTo("success");
        assertThat(result.at("/result/data/value").decimalValue()).isEqualByComparingTo("126");
        assertThat(call.required("source")).isEqualTo(source("assistant", first.runId(), 1));
        assertThat(result.required("source")).isEqualTo(source("tool", first.runId(), 1));
        assertThat(requests.get(2).required("messages")).containsExactly(initial.get(0), initial.get(1),
                initial.get(2), second.get(3), second.get(4), message("assistant", "算好了"), message("user", followUp));
        assertThat(requests.get(3).required("messages")).containsExactly(initial.get(0), initial.get(1),
                message("user", followUp));
    }

    @Test
    void exposesOnlyTheTwoSourceFieldsFromLocalMetadata() throws Exception {
        reply(DONE);
        ObjectNode metadata = mapper.createObjectNode().put("run_id", "previous-run").put("step_number", 4)
                .put("private_note", "local-only");
        String payload = """
                {"type":"tool_result","tool_name":"calculator","result":{"status":"success","data":{"value":0.3333333333333333333333333333333333}}}
                """;
        assertThat(client.chat(List.of(new ChatMessage("tool", payload, metadata)))).isEqualTo(DONE);
        server.verify();
        JsonNode request = requests.getFirst();
        assertThat(request.toString()).doesNotContain("local-only", "metadata", "private_note");
        String content = request.at("/messages/0/content").textValue();
        assertThat(content).contains("0.3333333333333333333333333333333333");
        JsonNode visible = mapper.readTree(content);
        assertThat(visible.required("source")).isEqualTo(source("tool", "previous-run", 4));
        assertThat(metadata.required("private_note").textValue()).isEqualTo("local-only");
    }

    @Test
    void leavesMissingAnswerForTheRuntimeToRepair() {
        reply("""
                {"type":"final","reasoning_summary":"计算完成"}
                """);
        reply(DONE);
        SessionService sessions = context.getBean(SessionService.class);
        String session = sessions.createSession("Alice");
        RunResult run = context.getBean(AgentRuntime.class).run("Alice", session, "好了吗？");
        server.verify();
        assertThat(requests).hasSize(2);
        assertThat(run.answer()).isEqualTo("算好了");
        assertThat(run.formatRepairs()).isOne();
        assertThat(requests.getLast().at("/messages/3/content").textValue()).contains("$.answer");
        assertThat(context.getBean(TraceRepository.class).findByRun("Alice", session, run.runId()))
                .extracting(TraceRepository.Step::errorPath).containsExactly("$.answer", null);
        assertThat(sessions.history("Alice", session)).hasSize(2);
    }

    @Test
    void stopsBeforeParsingWhenContentIsNull() {
        expect(withSuccess("""
                {"choices":[{"message":{"content":null}}]}
                """, APPLICATION_JSON));
        SessionService sessions = context.getBean(SessionService.class);
        String session = sessions.createSession("Alice");
        RunResult run = context.getBean(AgentRuntime.class).run("Alice", session, "好了吗？");
        server.verify();
        assertThat(requests).hasSize(1);
        assertThat(run.errorCode()).isEqualTo("model_transport_failed");
        assertThat(run.formatRepairs()).isZero();
        assertThat(context.getBean(TraceRepository.class).findByRun("Alice", session, run.runId()))
                .containsExactly(new TraceRepository.Step(1, "not_parsed", null, "model_transport_failed"));
        assertThat(sessions.history("Alice", session)).isEmpty();
    }

    @Test
    void returnsOnlyTheFirstContentVerbatim() {
        expect(withSuccess("""
                {"choices":[{"message":{"content":"  {not-json  "}},{"message":{"content":"ignored"}}]}
                """, APPLICATION_JSON));
        assertThat(client.chat(List.of(new ChatMessage("user", "输入")))).isEqualTo("  {not-json  ");
        server.verify();
    }

    @Test
    void readsUtf8JsonWhenTheGatewayOmitsContentType() {
        String body = """
                {"choices":[{"message":{"content":"算好了"}}]}
                """;
        expect(withSuccess().body(body.getBytes(StandardCharsets.UTF_8)));
        assertThat(client.chat(List.of(new ChatMessage("user", "输入")))).isEqualTo("算好了");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 401, 429, 503})
    void rejectsNonSuccessBeforeReadingTheBody(int status) {
        expect(withStatus(HttpStatusCode.valueOf(status)).contentType(APPLICATION_JSON)
                .body("{\"choices\":[{\"message\":{\"content\":\"private-body\"}}]}"));
        assertThat(transportFailure().getMessage()).contains("HTTP " + status);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \n\t", "null", "{", "{}", "{\"choices\":[]}", "{\"choices\":[{}]}",
            "{\"choices\":[{\"message\":{\"content\":\"private-body\"}}]} {}",
            "{\"choices\":[{\"message\":{}}]}", "{\"choices\":[{\"message\":{\"content\":123}}]}",
            "{\"choices\":[{\"message\":{\"content\":\"   \"}}]}"})
    void rejectsMissingOrMalformedResponse(String body) {
        expect(withSuccess(body, APPLICATION_JSON));
        transportFailure();
    }

    static List<IOException> timeouts() {
        String detail = "private-body " + KEY;
        return List.of(new HttpConnectTimeoutException(detail), new HttpTimeoutException(detail),
                new SocketTimeoutException(detail));
    }

    @ParameterizedTest
    @MethodSource("timeouts")
    void mapsTimeoutWithoutPropagatingTheUnderlyingMessage(IOException timeout) {
        expect(withException(timeout));
        assertThat(transportFailure().getMessage()).contains("超时");
    }

    @Test
    void dropsSensitiveDetailsOnIoFailure() {
        expect(withException(new IOException("private-body " + KEY)));
        assertThat(transportFailure().getMessage()).contains("读取失败");
    }

    private ModelTransportException transportFailure() {
        ModelTransportException failure = assertThrows(ModelTransportException.class,
                () -> client.chat(List.of(new ChatMessage("user", "private-input"))));
        server.verify();
        assertThat(requests).hasSize(1);
        assertThat(failure.getMessage()).doesNotContain(KEY, "private-body", "private-input");
        assertThat(failure.getCause()).isNull();
        return failure;
    }

    private ObjectNode message(String role, String content) {
        return mapper.createObjectNode().put("role", role).put("content", content);
    }

    private ObjectNode source(String role, String runId, int step) {
        return mapper.createObjectNode().put("role", role).put("run_id", runId).put("step_number", step);
    }
}
