package com.example.agentloop.llm;

import com.example.agentloop.model.ChatMessage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.List;

/** 一次 chat 发送一次非流式请求，原样返回首个候选的文本供 OutputParser 解析。 */
public final class OpenAiCompatibleClient implements LlmClient {
    private final RestClient client;
    private final ObjectMapper mapper;
    private final ObjectReader json;
    private final String model;

    public OpenAiCompatibleClient(RestClient client, ObjectMapper mapper, String model) {
        this.client = client;
        this.mapper = mapper;
        this.json = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.model = model;
    }

    @Override
    public String chat(List<ChatMessage> messages) {
        ObjectNode request = mapper.createObjectNode().put("model", model).put("stream", false);
        ArrayNode encodedMessages = request.putArray("messages");
        for (ChatMessage message : messages) {
            // 本地工具使用 JSON 文本协议，原生 tool 角色需要配套的 tool_call_id。
            String role = "tool".equals(message.role()) ? "user" : message.role();
            encodedMessages.addObject().put("role", role).put("content", contentForModel(message));
        }

        try {
            byte[] rawResponse = client.post().uri("/chat/completions")
                    .accept(MediaType.APPLICATION_JSON)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request).retrieve()
                    .onStatus(status -> !status.is2xxSuccessful(), (sent, received) -> {
                        throw new ModelTransportException("Chat Completions HTTP " + received.getStatusCode().value());
                    })
                    .body(byte[].class);
            if (rawResponse == null || rawResponse.length == 0) {
                throw new ModelTransportException("Chat Completions 响应为空");
            }
            JsonNode response = json.readTree(rawResponse);
            JsonNode content = response.path("choices").path(0).at("/message/content");
            if (!content.isTextual() || content.textValue().isBlank()) {
                throw new ModelTransportException("Chat Completions 响应缺少有效的 choices[0].message.content");
            }
            return content.textValue();
        } catch (RestClientException error) {
            // 底层异常可能包含服务返回的正文或请求细节。
            if (error.contains(HttpTimeoutException.class) || error.contains(SocketTimeoutException.class)) {
                throw new ModelTransportException("Chat Completions 请求超时");
            }
            throw new ModelTransportException("Chat Completions 请求或响应读取失败");
        } catch (IOException error) {
            throw new ModelTransportException("Chat Completions 响应不是合法 JSON");
        }
    }

    private String contentForModel(ChatMessage message) {
        boolean result = "tool".equals(message.role());
        JsonNode metadata = message.metadata();
        boolean call = "assistant".equals(message.role()) && metadata != null;
        if (!result && !call) {
            return message.content();
        }
        JsonNode payload;
        try {
            payload = json.readTree(message.content());
        } catch (JsonProcessingException error) {
            payload = null;
        }
        ObjectNode event;
        String eventType = result ? "tool_result" : "tool_call";
        if (payload instanceof ObjectNode object && eventType.equals(object.path("type").asText())) {
            event = object;
        } else if (result) {
            event = mapper.createObjectNode().put("type", "tool_result").put("result", message.content());
        } else {
            return message.content();
        }
        // 只传递用于对应调用和结果的来源，其他本地 metadata 留在应用内。
        ObjectNode source = event.putObject("source").put("role", message.role());
        if (metadata != null && metadata.path("run_id").isTextual() && metadata.path("step_number").isIntegralNumber()) {
            source.put("run_id", metadata.get("run_id").textValue());
            source.put("step_number", metadata.get("step_number").intValue());
        }
        return event.toString();
    }
}
