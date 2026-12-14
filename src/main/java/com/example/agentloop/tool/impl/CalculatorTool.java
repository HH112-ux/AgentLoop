package com.example.agentloop.tool.impl;

import com.example.agentloop.agent.ExecutionContext;
import com.example.agentloop.tool.Tool;
import com.example.agentloop.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;

@Component
public final class CalculatorTool implements Tool {
    private static final int MAX_EXPRESSION_LENGTH = 256;
    private static final int MAX_NESTING_DEPTH = 32;
    private static final BigDecimal MAX_ABSOLUTE_VALUE = new BigDecimal("1000000000000");
    private static final MathContext DIVISION_CONTEXT = MathContext.DECIMAL128;

    private final ObjectMapper mapper;

    public CalculatorTool(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String name() {
        return "calculator";
    }

    @Override
    public String description() {
        return ("计算十进制数、正负号和 + - * / 组成的表达式。括号最多嵌套 %d 层，"
                + "数字和中间结果的绝对值上限为 %s。除法保留至多 %d 位有效数字，采用 %s 舍入。")
                .formatted(MAX_NESTING_DEPTH, MAX_ABSOLUTE_VALUE.toPlainString(),
                        DIVISION_CONTEXT.getPrecision(), DIVISION_CONTEXT.getRoundingMode());
    }

    @Override
    public JsonNode parametersSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putObject("properties").putObject("expression")
                .put("type", "string").put("minLength", 1).put("maxLength", MAX_EXPRESSION_LENGTH);
        schema.putArray("required").add("expression");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments, ExecutionContext context) {
        try {
            BigDecimal value = new ExpressionParser(arguments.get("expression").textValue()).parse();
            return ToolResult.success(mapper.createObjectNode().put("value", value));
        } catch (IllegalArgumentException exception) {
            return ToolResult.failure("invalid_expression", exception.getMessage());
        }
    }

    private static final class ExpressionParser {
        private final String expression;
        private int position;
        private int nestingDepth;

        private ExpressionParser(String expression) {
            if (expression.length() > MAX_EXPRESSION_LENGTH) {
                throw new IllegalArgumentException("表达式超过 " + MAX_EXPRESSION_LENGTH + " 个字符");
            }
            this.expression = expression;
        }

        private BigDecimal parse() {
            BigDecimal result = expression();
            skipWhitespace();
            if (position != expression.length()) {
                throw invalidExpression();
            }
            return checked(result);
        }

        private BigDecimal expression() {
            BigDecimal value = term();
            while (true) {
                skipWhitespace();
                if (consume('+')) {
                    value = checked(value.add(term()));
                } else if (consume('-')) {
                    value = checked(value.subtract(term()));
                } else {
                    return value;
                }
            }
        }

        private BigDecimal term() {
            BigDecimal value = unary();
            while (true) {
                skipWhitespace();
                if (consume('*')) {
                    value = checked(value.multiply(unary()));
                } else if (consume('/')) {
                    BigDecimal divisor = unary();
                    if (divisor.signum() == 0) {
                        throw new IllegalArgumentException("不能除以零");
                    }
                    value = checked(value.divide(divisor, DIVISION_CONTEXT));
                } else {
                    return value;
                }
            }
        }

        private BigDecimal unary() {
            skipWhitespace();
            boolean negative = false;
            while (consume('+') || consume('-')) {
                if (expression.charAt(position - 1) == '-') {
                    negative = !negative;
                }
                skipWhitespace();
            }
            BigDecimal value = primary();
            return negative ? value.negate() : value;
        }

        private BigDecimal primary() {
            if (consume('(')) {
                nestingDepth++;
                if (nestingDepth > MAX_NESTING_DEPTH) {
                    throw new IllegalArgumentException("括号嵌套超过 " + MAX_NESTING_DEPTH + " 层");
                }
                BigDecimal value = expression();
                skipWhitespace();
                if (!consume(')')) {
                    throw invalidExpression();
                }
                nestingDepth--;
                return value;
            }
            return number();
        }

        private BigDecimal number() {
            int start = position;
            while (position < expression.length() && Character.isDigit(expression.charAt(position))) {
                position++;
            }
            if (consume('.')) {
                while (position < expression.length() && Character.isDigit(expression.charAt(position))) {
                    position++;
                }
            }
            try {
                return checked(new BigDecimal(expression.substring(start, position)));
            } catch (NumberFormatException exception) {
                throw invalidExpression();
            }
        }

        private BigDecimal checked(BigDecimal value) {
            if (value.abs().compareTo(MAX_ABSOLUTE_VALUE) > 0) {
                throw new IllegalArgumentException("数值绝对值不能超过 " + MAX_ABSOLUTE_VALUE.toPlainString());
            }
            return value;
        }

        private void skipWhitespace() {
            while (position < expression.length() && Character.isWhitespace(expression.charAt(position))) {
                position++;
            }
        }

        private boolean consume(char expected) {
            if (position < expression.length() && expression.charAt(position) == expected) {
                position++;
                return true;
            }
            return false;
        }

        private IllegalArgumentException invalidExpression() {
            return new IllegalArgumentException("表达式在位置 " + position + " 附近包含不支持的语法");
        }
    }
}
