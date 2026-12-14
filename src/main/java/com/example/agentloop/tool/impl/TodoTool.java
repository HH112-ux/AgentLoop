package com.example.agentloop.tool.impl;

import com.example.agentloop.agent.ExecutionContext;
import com.example.agentloop.repository.TodoRepository;
import com.example.agentloop.repository.TodoRepository.Todo;
import com.example.agentloop.tool.Tool;
import com.example.agentloop.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class TodoTool implements Tool {
    private final TodoRepository todos;
    private final ObjectMapper mapper;

    public TodoTool(TodoRepository todos, ObjectMapper mapper) {
        this.todos = todos;
        this.mapper = mapper;
    }

    @Override
    public String name() {
        return "todo";
    }

    @Override
    public String description() {
        return "管理当前会话的待办。add 按标题新增，list 列出待办，complete 按待办 ID 标记完成。";
    }

    @Override
    public JsonNode parametersSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ArrayNode actions = schema.putArray("oneOf");
        required(action(actions, "add"), "title").put("type", "string").put("pattern", "\\S");
        action(actions, "list");
        required(action(actions, "complete"), "todo_id")
                .put("type", "integer").put("minimum", 1).put("maximum", Long.MAX_VALUE);
        return schema;
    }

    private static ObjectNode action(ArrayNode actions, String name) {
        ObjectNode branch = actions.addObject().put("additionalProperties", false);
        required(branch, "action").put("const", name);
        return branch;
    }

    private static ObjectNode required(ObjectNode branch, String field) {
        branch.withArray("required").add(field);
        return branch.withObject("/properties").putObject(field);
    }

    @Override
    @Transactional
    public ToolResult execute(JsonNode arguments, ExecutionContext context) {
        String userId = context.userId();
        String sessionId = context.sessionId();
        return switch (arguments.get("action").textValue()) {
            case "add" -> ToolResult.success(item(todos.add(userId, sessionId, arguments.get("title").textValue())));
            case "list" -> {
                ObjectNode data = mapper.createObjectNode();
                ArrayNode items = data.putArray("items");
                todos.list(userId, sessionId).forEach(todo -> items.add(item(todo)));
                yield ToolResult.success(data);
            }
            case "complete" -> complete(userId, sessionId, arguments.get("todo_id").longValue());
            default -> throw new IllegalArgumentException("未知待办动作");
        };
    }

    private ObjectNode item(Todo todo) {
        return mapper.createObjectNode().put("todo_id", todo.todoId())
                .put("title", todo.title()).put("completed", todo.completed());
    }

    private ToolResult complete(String userId, String sessionId, long todoId) {
        int updated = todos.complete(userId, sessionId, todoId);
        if (updated == 0 && !todos.isCompleted(userId, sessionId, todoId)) {
            return ToolResult.failure("todo_not_found", "当前会话中找不到该待办");
        }
        return ToolResult.success(mapper.createObjectNode().put("todo_id", todoId)
                .put("completed", true).put("already_completed", updated == 0));
    }
}
