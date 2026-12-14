package com.example.agentloop.tool.impl;

import com.example.agentloop.AgentLoopApplication;
import com.example.agentloop.agent.AgentRuntime;
import com.example.agentloop.llm.FakeLlmClient;
import com.example.agentloop.llm.LlmClient;
import com.example.agentloop.model.ToolCall;
import com.example.agentloop.repository.TodoRepository;
import com.example.agentloop.session.SessionAccessException;
import com.example.agentloop.session.SessionService;
import com.example.agentloop.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessException;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TodoToolTest {
    @TempDir
    Path directory;

    private ConfigurableApplicationContext app;
    private AgentRuntime runtime;
    private SessionService sessions;
    private TodoRepository todos;
    private ObjectMapper mapper;

    @BeforeEach
    void openDatabase() {
        app = new SpringApplicationBuilder(AgentLoopApplication.class, OfflineModel.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                .run("--spring.datasource.url=jdbc:sqlite:" + directory.resolve("todos.db"), "--logging.level.root=WARN");
        runtime = app.getBean(AgentRuntime.class);
        sessions = app.getBean(SessionService.class);
        todos = app.getBean(TodoRepository.class);
        mapper = app.getBean(ObjectMapper.class);
    }

    @AfterEach
    void closeDatabase() {
        app.close();
    }

    @Test
    void scopesReadsAndUpdatesToOneWindowAcrossRestart() {
        String a = sessions.createSession("Alice");
        String b = sessions.createSession("Alice");
        String c = sessions.createSession("Bob");
        JsonNode added = success("Alice", a, action("add").put("title", "复核 130"));
        long id = added.required("todo_id").longValue();
        assertThat(id).isPositive();
        assertThat(added).isEqualTo(mapper.createObjectNode()
                .put("todo_id", id).put("title", "复核 130").put("completed", false));
        assertThat(items("Alice", a)).containsExactly(added);
        assertThat(items("Alice", b)).isEmpty();
        assertThat(items("Bob", c)).isEmpty();

        ObjectNode complete = action("complete").put("todo_id", id);
        assertThat(todos.complete("Alice", b, id)).isZero();
        assertThat(todos.complete("Bob", c, id)).isZero();
        assertThat(call("Alice", b, complete).errorCode()).isEqualTo("todo_not_found");
        assertThat(call("Bob", c, complete).errorCode()).isEqualTo("todo_not_found");
        assertThat(items("Alice", a)).containsExactly(added);

        JsonNode first = success("Alice", a, complete);
        assertThat(first).isEqualTo(mapper.createObjectNode().put("todo_id", id)
                .put("completed", true).put("already_completed", false));
        closeDatabase();
        openDatabase();

        assertThat(items("Alice", a)).containsExactly(mapper.createObjectNode()
                .put("todo_id", id).put("title", "复核 130").put("completed", true));
        assertThat(todos.complete("Alice", a, id)).isZero();
        JsonNode repeated = success("Alice", a, complete);
        assertThat(repeated).isEqualTo(mapper.createObjectNode().put("todo_id", id)
                .put("completed", true).put("already_completed", true));
        assertThat(success("Alice", a, complete)).isEqualTo(repeated);
        assertThat(call("Alice", b, complete).errorCode()).isEqualTo("todo_not_found");
        assertThat(call("Bob", c, complete).errorCode()).isEqualTo("todo_not_found");
        assertThat(call("Alice", a, action("complete").put("todo_id", id + 1)).errorCode())
                .isEqualTo("todo_not_found");
    }

    @Test
    void completesOnlyTheRequestedIdWhenTwoTitlesMatch() {
        String a = sessions.createSession("Alice");
        ObjectNode add = action("add").put("title", "复核 130");
        JsonNode first = success("Alice", a, add);
        JsonNode second = success("Alice", a, add);
        long secondId = second.required("todo_id").longValue();
        assertThat(secondId).isNotEqualTo(first.required("todo_id").longValue());

        success("Alice", a, action("complete").put("todo_id", secondId));

        assertThat(items("Alice", a)).containsExactly(first, mapper.createObjectNode()
                .put("todo_id", secondId).put("title", "复核 130").put("completed", true));
    }

    @Test
    void checksTheUserEvenWhenTheSessionIdIsIdentical() {
        String a = sessions.createSession("Alice");
        JsonNode added = success("Alice", a, action("add").put("title", "Alice's review"));
        long id = added.required("todo_id").longValue();

        assertThrows(SessionAccessException.class, () -> call("Bob", a, action("complete").put("todo_id", id)));
        assertThat(todos.list("Bob", a)).isEmpty();
        assertThat(todos.complete("Bob", a, id)).isZero();
        assertThrows(DataAccessException.class, () -> todos.add("Bob", a, "错误归属"));
        assertThat(items("Alice", a)).containsExactly(added);
        assertThat(todos.complete("Alice", a, id)).isOne();
        assertThat(todos.isCompleted("Bob", a, id)).isFalse();
    }

    @Test
    void rejectsMissingFieldsWrongTypesAndFieldsFromOtherActions() throws Exception {
        String a = sessions.createSession("Alice");
        String invalidArguments = """
                {}
                {"action":"remove"}
                {"action":"add"}
                {"action":"complete"}
                {"action":"add","title":"   "}
                {"action":"add","title":123}
                {"action":"add","title":"复核","todo_id":1}
                {"action":"list","title":"复核"}
                {"action":"list","todo_id":1}
                {"action":"complete","title":"复核","todo_id":1}
                {"action":"complete","todo_id":"1"}
                {"action":"complete","todo_id":0}
                {"action":"complete","todo_id":1.5}
                {"action":"complete","todo_id":18446744073709551617}
                """;
        for (String raw : invalidArguments.lines().toList()) {
            assertThat(call("Alice", a, mapper.readTree(raw)).errorCode()).as(raw).isEqualTo("schema_validation_failed");
        }
        assertThat(items("Alice", a)).isEmpty();
    }

    @Test
    void rejectsOwnershipArgumentsOnEveryActionWithoutChangingData() {
        String a = sessions.createSession("Alice");
        JsonNode added = success("Alice", a, action("add").put("title", "复核 130"));
        for (String field : List.of("userId", "sessionId", "user_id", "session_id", "runId", "run_id")) {
            for (ObjectNode args : List.of(action("add").put("title", "多余记录"), action("list"),
                    action("complete").put("todo_id", added.get("todo_id").longValue()))) {
                args.put(field, "other");
                assertThat(call("Alice", a, args).errorCode()).as(args.toString()).isEqualTo("schema_validation_failed");
            }
        }
        assertThat(items("Alice", a)).containsExactly(added);
    }

    private ObjectNode action(String name) {
        return mapper.createObjectNode().put("action", name);
    }

    private JsonNode items(String userId, String sessionId) {
        JsonNode items = success(userId, sessionId, action("list")).required("items");
        assertThat(items.isArray()).isTrue();
        return items;
    }

    private JsonNode success(String userId, String sessionId, JsonNode arguments) {
        ToolResult result = call(userId, sessionId, arguments);
        assertThat(result.status()).as(result.toString()).isEqualTo("success");
        return result.data();
    }

    private ToolResult call(String userId, String sessionId, JsonNode arguments) {
        return runtime.executeTool(userId, sessionId, new ToolCall("todo", arguments, "处理当前窗口的待办"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class OfflineModel {
        @Bean
        LlmClient model() {
            return new FakeLlmClient();
        }
    }
}
