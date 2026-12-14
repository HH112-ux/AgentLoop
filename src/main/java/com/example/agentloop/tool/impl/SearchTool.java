package com.example.agentloop.tool.impl;

import com.example.agentloop.agent.ExecutionContext;
import com.example.agentloop.tool.Tool;
import com.example.agentloop.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

@Component
public final class SearchTool implements Tool {
    private record Entry(String title, String content, boolean simulated) {
    }

    private static final List<Entry> DOCUMENTS = List.of(
            new Entry("上海天气（模拟数据）", "模拟数据：上海周五天气多云，最高气温 18°C，最低气温 12°C，建议携带雨伞。", true)
    );

    private final ObjectMapper mapper;

    public SearchTool(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String name() {
        return "search";
    }

    @Override
    public String description() {
        return "检索固定本地资料，含上海天气模拟数据。用空格分隔关键词，所有关键词都需命中。";
    }

    @Override
    public JsonNode parametersSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putObject("properties").putObject("query")
                .put("type", "string").put("minLength", 1).put("maxLength", 200);
        schema.putArray("required").add("query");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments, ExecutionContext context) {
        ObjectNode data = mapper.createObjectNode();
        ArrayNode items = data.putArray("items");
        String query = arguments.get("query").textValue().strip().toLowerCase(Locale.ROOT);
        if (query.isEmpty()) {
            return ToolResult.success(data);
        }
        String[] terms = query.split("\\p{javaWhitespace}+");
        for (Entry document : DOCUMENTS) {
            String searchableText = (document.title() + " " + document.content()).toLowerCase(Locale.ROOT);
            if (Arrays.stream(terms).allMatch(searchableText::contains)) {
                items.add(mapper.<JsonNode>valueToTree(document));
            }
        }
        return ToolResult.success(data);
    }
}
