package com.example.agentloop.tool;

import com.example.agentloop.agent.ExecutionContext;
import com.example.agentloop.tool.impl.CalculatorTool;
import com.example.agentloop.tool.impl.SearchTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolExecutorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolRegistry registry = new ToolRegistry(List.of(new CalculatorTool(mapper), new SearchTool(mapper)), mapper);
    private final ToolExecutor executor = new ToolExecutor(registry, mapper);
    private final ExecutionContext context = new ExecutionContext("Alice", "window-a", "run-1");

    @Test
    void calculatesTheRequestedProduct() {
        ToolResult result = calculate("18 * 7");

        assertThat(result.status()).isEqualTo("success");
        assertThat(result.data().get("value").decimalValue()).isEqualByComparingTo("126");
        assertThat(result.errorCode()).isNull();
        assertThat(result.truncated()).isFalse();
    }

    @Test
    void followsOperatorPrecedenceAndSupportsParenthesesAndUnarySigns() {
        assertThat(value("2 + 3 * 4")).isEqualByComparingTo("14");
        assertThat(value("(2 + 3) * -4")).isEqualByComparingTo("-20");
        assertThat(value("+0.1 + 0.2")).isEqualByComparingTo("0.3");
        assertThat(value("1 / 3")).isEqualByComparingTo("0.3333333333333333333333333333333333");
    }

    @Test
    void reportsDivisionByZeroAndRejectsExpressionsOutsideTheWhitelist() {
        ToolResult zero = calculate("3 / (2 - 2)");
        assertThat(zero.errorCode()).isEqualTo("invalid_expression");
        assertThat(zero.error()).contains("不能除以零");

        for (String expression : List.of("2 ** 3", "sqrt(4)", "(1 + 2", "1e5", "2 3", "1 +")) {
            ToolResult result = calculate(expression);
            assertThat(result.status()).as(expression).isEqualTo("error");
            assertThat(result.errorCode()).as(expression).isEqualTo("invalid_expression");
        }
    }

    @Test
    void enforcesExpressionLengthRangeAndNestingLimits() {
        assertThat(value("1" + " ".repeat(255))).isEqualByComparingTo("1");
        assertThat(calculate("1".repeat(257)).errorCode()).isEqualTo("schema_validation_failed");
        assertThat(value("1000000000000")).isEqualByComparingTo("1000000000000");
        ToolResult outsideRange = calculate("1000000000000 + 1 - 1");
        assertThat(outsideRange.errorCode()).isEqualTo("invalid_expression");
        assertThat(outsideRange.error()).contains("绝对值不能超过");

        assertThat(value("(".repeat(32) + "1" + ")".repeat(32))).isEqualByComparingTo("1");
        ToolResult tooDeep = calculate("(".repeat(33) + "1" + ")".repeat(33));
        assertThat(tooDeep.errorCode()).isEqualTo("invalid_expression");
        assertThat(tooDeep.error()).contains("嵌套超过 32 层");
    }

    @Test
    void returnsSearchMatchesAndAnItemsArrayForNoMatches() {
        JsonNode items = search("上海 周五 天气");
        assertThat(items).hasSize(1);
        assertThat(items.at("/0/simulated").booleanValue()).isTrue();
        assertThat(items.at("/0/content").asText()).contains("模拟数据", "雨伞");
        assertThat(search("月球基地")).isEmpty();
        assertThat(search("上海 月球基地")).isEmpty();
    }

    @Test
    void reportsAnUnknownToolWithItsOwnErrorCode() {
        ToolResult result = executor.execute("not_registered", mapper.createObjectNode(), context);
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.errorCode()).isEqualTo("unknown_tool");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"expression\":18}", "{\"expression\":\"\"}", "{\"expression\":\"1\",\"extra\":1}"})
    void schemaErrorsDoNotEnterTheToolImplementation(String arguments) throws Exception {
        CalculatorTool tool = spy(new CalculatorTool(mapper));
        ToolExecutor checkedExecutor = new ToolExecutor(new ToolRegistry(List.of(tool), mapper), mapper);

        ToolResult result = checkedExecutor.execute("calculator", mapper.readTree(arguments), context);

        assertThat(result.status()).isEqualTo("error");
        assertThat(result.errorCode()).isEqualTo("schema_validation_failed");
        verify(tool, never()).execute(any(), any());
    }

    @Test
    void reportsExceptionsThrownByTools() {
        Tool tool = fixture();
        when(tool.execute(any(), same(context))).thenThrow(new IllegalStateException("内部错误详情"));
        ToolResult result = runFixture(tool);
        assertThat(result.errorCode()).isEqualTo("tool_execution_failed");
        assertThat(result.error()).isNotBlank().doesNotContain("内部错误详情");
    }

    @Test
    void truncatesOversizedResultsWhileKeepingThemValidJson() throws Exception {
        Tool tool = fixture();
        when(tool.execute(any(), same(context))).thenReturn(ToolResult.success(
                mapper.createObjectNode().put("content", "内容𠮷\n\"\\".repeat(500))));
        ToolResult result = runFixture(tool);
        String encoded = mapper.writeValueAsString(result);
        JsonNode decoded = mapper.readTree(encoded);

        assertThat(encoded.length()).isLessThanOrEqualTo(256);
        assertThat(decoded.get("status").asText()).isEqualTo("success");
        assertThat(decoded.get("truncated").booleanValue()).isTrue();
        String preview = decoded.get("data").textValue();
        assertThat(preview).contains("内容𠮷");
        assertValidSurrogatePairs(preview);
    }

    @ParameterizedTest
    @ValueSource(strings = {"𠮷错", "\n\"\\𠮷"})
    void truncatesOversizedErrorMessagesWithoutExceedingTheConfiguredLimit(String chunk) throws Exception {
        Tool tool = fixture();
        when(tool.execute(any(), same(context))).thenReturn(ToolResult.failure("fixture_error", "提示" + chunk.repeat(400)));
        ToolResult result = runFixture(tool);
        String encoded = mapper.writeValueAsString(result);
        JsonNode decoded = mapper.readTree(encoded);

        assertThat(encoded.length()).isLessThanOrEqualTo(256);
        assertThat(decoded.get("errorCode").asText()).isEqualTo("fixture_error");
        assertThat(decoded.get("truncated").asBoolean()).isTrue();
        assertThat(decoded.get("data").isNull()).isTrue();
        assertThat(result.error()).startsWith("提示").hasSizeLessThanOrEqualTo(120);
        assertValidSurrogatePairs(decoded.get("error").asText());
    }

    private ToolResult calculate(String expression) {
        return executor.execute("calculator", mapper.createObjectNode().put("expression", expression), context);
    }

    private BigDecimal value(String expression) {
        return calculate(expression).data().get("value").decimalValue();
    }

    private JsonNode search(String query) {
        ToolResult result = executor.execute("search", mapper.createObjectNode().put("query", query), context);
        assertThat(result.status()).isEqualTo("success");
        JsonNode items = result.data().get("items");
        assertThat(items.isArray()).isTrue();
        return items;
    }

    private Tool fixture() {
        Tool tool = mock(Tool.class);
        when(tool.name()).thenReturn("fixture");
        when(tool.description()).thenReturn("测试工具");
        when(tool.parametersSchema()).thenReturn(mapper.createObjectNode().put("type", "object"));
        return tool;
    }

    private ToolResult runFixture(Tool tool) {
        ToolExecutor limited = new ToolExecutor(new ToolRegistry(List.of(tool), mapper), mapper, 256);
        return limited.execute("fixture", mapper.createObjectNode(), context);
    }

    private void assertValidSurrogatePairs(String value) {
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isHighSurrogate(current)) {
                assertThat(index + 1).isLessThan(value.length());
                assertThat(Character.isLowSurrogate(value.charAt(++index))).isTrue();
            } else {
                assertThat(Character.isLowSurrogate(current)).isFalse();
            }
        }
    }
}
