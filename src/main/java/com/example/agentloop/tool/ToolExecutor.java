package com.example.agentloop.tool;

import com.example.agentloop.agent.ExecutionContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import com.networknt.schema.ValidationMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@Component
public final class ToolExecutor {
    public static final String UNKNOWN_TOOL = "unknown_tool";
    public static final String SCHEMA_VALIDATION_FAILED = "schema_validation_failed";
    public static final String TOOL_EXECUTION_FAILED = "tool_execution_failed";

    private static final int MAX_ERROR_LENGTH = 120;
    private final ToolRegistry registry;
    private final ObjectMapper mapper;
    private final int maxResultCharacters;

    @Autowired
    public ToolExecutor(ToolRegistry registry, ObjectMapper mapper) {
        this(registry, mapper, 2048);
    }

    public ToolExecutor(ToolRegistry registry, ObjectMapper mapper, int maxResultCharacters) {
        if (maxResultCharacters < 256) {
            throw new IllegalArgumentException("工具结果上限至少为 256 个字符");
        }
        this.registry = registry;
        this.mapper = mapper;
        this.maxResultCharacters = maxResultCharacters;
    }

    public ToolResult execute(String toolName, JsonNode arguments, ExecutionContext context) {
        return executeDetailed(toolName, arguments, context).result();
    }

    public ToolExecution executeDetailed(String toolName, JsonNode arguments, ExecutionContext context) {
        long started = System.nanoTime();
        ToolRegistry.RegisteredTool registered = registry.find(toolName);
        if (registered == null) {
            return rejected(started, UNKNOWN_TOOL, "没有注册名为 " + toolName + " 的工具");
        }

        if (arguments == null) {
            return rejected(started, SCHEMA_VALIDATION_FAILED, "参数必须是 JSON 对象");
        }
        JsonNode input = arguments.deepCopy();
        Set<ValidationMessage> violations = registered.validator().validate(input);
        if (!violations.isEmpty()) {
            String message = violations.stream().map(ValidationMessage::getMessage)
                    .min(String::compareTo).orElseThrow();
            return rejected(started, SCHEMA_VALIDATION_FAILED, message);
        }

        try {
            ToolResult result = registered.tool().execute(input, context);
            return new ToolExecution(fit(result), true, elapsedMillis(started));
        } catch (RuntimeException exception) {
            return new ToolExecution(ToolResult.failure(TOOL_EXECUTION_FAILED, "工具执行异常"),
                    true, elapsedMillis(started));
        }
    }

    private ToolExecution rejected(long started, String code, String message) {
        return new ToolExecution(fit(ToolResult.failure(code, message)), false, elapsedMillis(started));
    }

    private static long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private ToolResult fit(ToolResult result) {
        if (result == null) {
            return ToolResult.failure(TOOL_EXECUTION_FAILED, "工具返回了空结果");
        }
        String error = result.error();
        if ((error == null || error.length() <= MAX_ERROR_LENGTH) && encode(result).length() <= maxResultCharacters) {
            return result;
        }
        if (error != null) {
            return fitPrefix(error, MAX_ERROR_LENGTH, prefix ->
                    new ToolResult(result.status(), null, result.errorCode(), prefix, true));
        }
        JsonNode data = result.data();
        String preview = data != null && data.isTextual() ? data.textValue() : encode(data);
        return fitPrefix(preview, maxResultCharacters, prefix ->
                new ToolResult(result.status(), TextNode.valueOf(prefix), result.errorCode(), null, true));
    }

    // 按整个响应编码后的长度找最长前缀，计入引号、换行等字符的 JSON 转义开销。
    private ToolResult fitPrefix(String text, int limit, Function<String, ToolResult> withPrefix) {
        int low = 0;
        int high = Math.min(text.length(), limit);
        ToolResult best = null;
        while (low <= high) {
            int middle = low + (high - low) / 2;
            int end = middle;
            if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            ToolResult candidate = withPrefix.apply(text.substring(0, end));
            if (encode(candidate).length() <= maxResultCharacters) {
                best = candidate;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        if (best == null) {
            return new ToolResult("error", null, TOOL_EXECUTION_FAILED, "工具结果元数据超长", true);
        }
        return best;
    }

    private String encode(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("工具结果无法编码为 JSON", exception);
        }
    }
}
