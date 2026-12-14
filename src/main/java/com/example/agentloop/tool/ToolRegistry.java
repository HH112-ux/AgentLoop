package com.example.agentloop.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Component
public final class ToolRegistry {
    record RegisteredTool(Tool tool, JsonSchema validator) {
    }

    private final Map<String, RegisteredTool> toolsByName;
    private final String modelDefinitionsJson;

    public ToolRegistry(List<Tool> tools, ObjectMapper mapper) {
        Map<String, Tool> ordered = new TreeMap<>();
        for (Tool tool : tools) {
            String name = tool.name();
            if (name == null || name.isBlank()) {
                throw new IllegalStateException("工具名不能为空");
            }
            if (ordered.putIfAbsent(name, tool) != null) {
                throw new IllegalStateException("工具名重复：" + name);
            }
        }

        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V7);
        Map<String, RegisteredTool> index = new LinkedHashMap<>();
        ArrayNode definitions = mapper.createArrayNode();
        ordered.forEach((name, tool) -> {
            JsonNode schema = tool.parametersSchema();
            if (schema == null || !schema.isObject()) {
                throw new IllegalStateException("工具 " + name + " 的 parameters Schema 必须是对象");
            }
            // 工具提供的 JsonNode 可能可变，声明和校验器共用注册时的快照。
            JsonNode snapshot = schema.deepCopy();
            index.put(name, new RegisteredTool(tool, factory.getSchema(snapshot)));
            definitions.addObject()
                    .put("name", name)
                    .put("description", tool.description())
                    .set("parameters", snapshot);
        });
        this.toolsByName = Collections.unmodifiableMap(index);
        this.modelDefinitionsJson = definitions.toString();
    }

    public List<String> names() {
        return List.copyOf(toolsByName.keySet());
    }

    public String modelDefinitionsJson() {
        return modelDefinitionsJson;
    }

    RegisteredTool find(String name) {
        return toolsByName.get(name);
    }
}
