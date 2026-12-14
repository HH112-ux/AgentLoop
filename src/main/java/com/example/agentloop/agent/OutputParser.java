package com.example.agentloop.agent;

import com.example.agentloop.model.AgentOutput;
import com.example.agentloop.model.FinalAnswer;
import com.example.agentloop.model.ToolCall;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

@Component
public final class OutputParser {
    private static final Pattern SUMMARY_BREAK = Pattern.compile("\\R|[。！？!?]\\s*\\S|\\.\\s+\\S");
    private final ObjectReader reader;

    public OutputParser(ObjectMapper mapper) {
        this.reader = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    public AgentOutput parse(String rawOutput) {
        JsonNode root = readObject(rawOutput);
        return switch (requiredText(root, "type")) {
            case "tool_call" -> {
                String toolName = requiredText(root, "tool_name");
                JsonNode arguments = requiredField(root, "arguments");
                if (!arguments.isObject()) {
                    throw new OutputParseException("$.arguments", "必须是 JSON 对象");
                }
                String reasoningSummary = requiredSummary(root);
                yield new ToolCall(toolName, arguments, reasoningSummary);
            }
            case "final" -> {
                String answer = requiredText(root, "answer");
                String reasoningSummary = requiredSummary(root);
                yield new FinalAnswer(answer, reasoningSummary);
            }
            default -> throw new OutputParseException("$.type", "必须是 tool_call 或 final");
        };
    }

    private JsonNode readObject(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            throw new OutputParseException("$", "缺少模型输出");
        }
        try {
            JsonNode root = reader.readTree(rawOutput);
            if (!root.isObject()) {
                throw new OutputParseException("$", "必须是 JSON 对象");
            }
            return root;
        } catch (JsonProcessingException e) {
            throw new OutputParseException("$", "需要单个合法的 JSON 对象，字段名不能重复");
        }
    }

    private static JsonNode requiredField(JsonNode root, String name) {
        JsonNode value = root.get(name);
        if (value == null) {
            throw new OutputParseException("$." + name, "缺少必填字段");
        }
        return value;
    }

    private static String requiredText(JsonNode root, String name) {
        JsonNode value = requiredField(root, name);
        if (!value.isTextual() || value.textValue().isBlank()) {
            throw new OutputParseException("$." + name, "必须是非空字符串");
        }
        return value.textValue();
    }

    private static String requiredSummary(JsonNode root) {
        String summary = requiredText(root, "reasoning_summary");
        if (summary.codePointCount(0, summary.length()) > AgentOutput.MAX_SUMMARY_CODE_POINTS
                || SUMMARY_BREAK.matcher(summary).find()) {
            throw new OutputParseException("$.reasoning_summary",
                    "请用一句可公开的简短说明，限一行，最多 " + AgentOutput.MAX_SUMMARY_CODE_POINTS + " 个 Unicode 码点");
        }
        return summary;
    }
}
