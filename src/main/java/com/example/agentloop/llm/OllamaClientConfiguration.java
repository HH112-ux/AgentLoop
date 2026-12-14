package com.example.agentloop.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;

@Configuration(proxyBeanMethods = false)
public class OllamaClientConfiguration {
    @Bean
    @Fallback
    @ConditionalOnProperty(prefix = "llm", name = "enabled", havingValue = "false", matchIfMissing = true)
    LlmClient ollamaClient(RestClient.Builder builder, ObjectMapper mapper, OllamaProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.getConnectTimeout())
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.getReadTimeout());
        RestClient client = builder.baseUrl(properties.getBaseUrl())
                .requestFactory(requestFactory)
                .build();

        return chat -> {
            try {
                ObjectNode request = mapper.createObjectNode()
                        .put("model", properties.getModel())
                        .put("stream", false)
                        .put("format", "json")
                        .put("think", false);
                ArrayNode messages = request.putArray("messages");
                chat.forEach(message -> messages.addObject()
                        .put("role", message.role())
                        .put("content", message.content()));

                JsonNode response = client.post()
                        .uri("/api/chat")
                        .body(request)
                        .retrieve()
                        .body(JsonNode.class);
                JsonNode content = response == null ? null : response.at("/message/content");
                if (content == null || !content.isTextual() || content.textValue().isBlank()) {
                    throw new ModelTransportException("Ollama 未返回模型文本");
                }
                return content.textValue();
            } catch (RestClientException error) {
                throw new ModelTransportException("Ollama 模型请求失败", error);
            }
        };
    }
}
