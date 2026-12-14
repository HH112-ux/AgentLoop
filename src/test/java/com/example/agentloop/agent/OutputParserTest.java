package com.example.agentloop.agent;

import com.example.agentloop.model.AgentOutput;
import com.example.agentloop.model.FinalAnswer;
import com.example.agentloop.model.ToolCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class OutputParserTest {
    private final OutputParser parser = new OutputParser(new ObjectMapper());

    @ParameterizedTest
    @MethodSource("promptExamples")
    void mapsSystemPromptExamplesToRecords(String json, AgentOutput expected) {
        assertEquals(expected, parser.parse(json));
    }

    static Stream<Arguments> promptExamples() {
        List<String> examples = SystemPrompt.TEXT.lines().filter(line -> line.startsWith("{")).toList();
        JsonNode parameters = JsonNodeFactory.instance.objectNode().put("expression", "18 * 7");
        return Stream.of(
                arguments(examples.get(0), new ToolCall("calculator", parameters, "需要计算乘积")),
                arguments(examples.get(1), new FinalAnswer("18 乘以 7 等于 126。", "已取得计算结果"))
        );
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ", "{", "null", "[]", "42", "not JSON",
            "{\"type\":\"final\",\"answer\":\"ok\",\"reasoning_summary\":\"完成\"} {}",
            "{\"type\":\"final\",\"answer\":\"a\",\"answer\":\"b\",\"reasoning_summary\":\"完成\"}"
    })
    void requiresOneWellFormedObject(String rawOutput) {
        OutputParseException error = assertThrows(OutputParseException.class, () -> parser.parse(rawOutput));
        assertEquals("$", error.path());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            $.type              | {}
            $.type              | {"type":"unknown"}
            $.type              | {"type":false}
            $.tool_name         | {"type":"tool_call","arguments":{},"reasoning_summary":"需要计算"}
            $.tool_name         | {"type":"tool_call","tool_name":7,"arguments":{},"reasoning_summary":"需要计算"}
            $.arguments         | {"type":"tool_call","tool_name":"calculator","reasoning_summary":"需要计算"}
            $.arguments         | {"type":"tool_call","tool_name":"calculator","arguments":[],"reasoning_summary":"需要计算"}
            $.arguments         | {"type":"tool_call","tool_name":"calculator","arguments":null,"reasoning_summary":"需要计算"}
            $.answer            | {"type":"final","reasoning_summary":"已算好"}
            $.answer            | {"type":"final","answer":126,"reasoning_summary":"已算好"}
            $.answer            | {"type":"final","answer":"  ","reasoning_summary":"已算好"}
            $.reasoning_summary | {"type":"tool_call","tool_name":"calculator","arguments":{}}
            $.reasoning_summary | {"type":"final","answer":"算好了"}
            $.reasoning_summary | {"type":"final","answer":"算好了","reasoning_summary":false}
            $.reasoning_summary | {"type":"final","answer":"算好了","reasoning_summary":""}
            $.reasoning_summary | {"type":"final","answer":"算好了","reasoning_summary":"已计算。已核对。"}
            $.reasoning_summary | {"type":"final","answer":"算好了","reasoning_summary":"已计算\\n已核对"}
            """)
    void reportsInvalidField(String path, String json) {
        OutputParseException error = assertThrows(OutputParseException.class, () -> parser.parse(json));
        assertEquals(path, error.path());
        assertTrue(error.getMessage().contains(path));
    }

    @Test
    void leavesNumericExpressionForToolSchemaValidation() {
        ToolCall call = assertInstanceOf(ToolCall.class, parser.parse("""
                {"type":"tool_call","tool_name":"calculator","arguments":{"expression":18},"reasoning_summary":"需要计算"}
                """));
        JsonNode expression = call.arguments().get("expression");
        assertTrue(expression.isNumber());
        assertEquals(18, expression.intValue());
    }

    @Test
    void countsSummaryLengthInUnicodeCodePoints() {
        String template = """
                {"type":"final","answer":"算好了","reasoning_summary":"%s"}
                """;
        String atLimit = "𠮷".repeat(AgentOutput.MAX_SUMMARY_CODE_POINTS);
        assertEquals(atLimit, parser.parse(template.formatted(atLimit)).reasoningSummary());
        OutputParseException error = assertThrows(OutputParseException.class,
                () -> parser.parse(template.formatted(atLimit + "。")));
        assertEquals("$.reasoning_summary", error.path());
    }
}
