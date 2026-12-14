package com.example.agentloop.tool;

import com.example.agentloop.agent.ExecutionContext;
import com.example.agentloop.tool.impl.CalculatorTool;
import com.example.agentloop.tool.impl.SearchTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolRegistryTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void rejectsDuplicateNamesAtConstruction() {
        Tool first = new CalculatorTool(mapper);
        Tool second = new CalculatorTool(mapper);

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new ToolRegistry(List.of(first, second), mapper));

        assertThat(error).hasMessageContaining("工具名重复：calculator");
    }

    @Test
    void exposesTheRegisteredSchemasAndDescriptionsAsImmutableDefinitions() throws Exception {
        Tool calculator = new CalculatorTool(mapper);
        Tool search = new SearchTool(mapper);
        ToolRegistry registry = new ToolRegistry(List.of(search, calculator), mapper);

        assertThat(registry.names()).containsExactly("calculator", "search");
        JsonNode definitions = mapper.readTree(registry.modelDefinitionsJson());
        assertThat(definitions).hasSize(2);
        assertThat(definitions.get(0).get("name").asText()).isEqualTo("calculator");
        assertThat(definitions.get(0).get("description").asText()).contains("34 位有效数字");
        assertThat(definitions.get(0).get("parameters")).isEqualTo(calculator.parametersSchema());
        assertThat(definitions.get(1).get("parameters")).isEqualTo(search.parametersSchema());

        assertThrows(UnsupportedOperationException.class, () -> registry.names().add("extra"));
    }

    @Test
    void usesOneSchemaSnapshotForTheModelAndTheExecutor() throws Exception {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ObjectNode unit = schema.putObject("properties").putObject("unit").put("const", "kg");
        schema.putArray("required").add("unit");
        Tool tool = mock(Tool.class);
        when(tool.name()).thenReturn("weigh");
        when(tool.description()).thenReturn("称重");
        when(tool.parametersSchema()).thenReturn(schema);
        ExecutionContext context = new ExecutionContext("Alice", "window-a", "run-1");
        when(tool.execute(any(), same(context))).thenReturn(ToolResult.success(mapper.createObjectNode()));

        ToolRegistry registry = new ToolRegistry(List.of(tool), mapper);
        ToolExecutor executor = new ToolExecutor(registry, mapper);
        unit.put("const", "lb");

        JsonNode published = mapper.readTree(registry.modelDefinitionsJson());
        assertThat(published.at("/0/parameters/properties/unit/const").asText()).isEqualTo("kg");
        ToolResult invalid = executor.execute("weigh", mapper.createObjectNode().put("unit", "lb"), context);
        assertThat(invalid.errorCode()).isEqualTo("schema_validation_failed");
        verify(tool, never()).execute(any(), any());

        JsonNode valid = mapper.createObjectNode().put("unit", "kg");
        assertThat(executor.execute("weigh", valid, context).status()).isEqualTo("success");
        verify(tool).execute(eq(valid), same(context));
        verify(tool).parametersSchema();
    }
}
