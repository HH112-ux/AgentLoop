package com.example.agentloop.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.Assert;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;

@ConfigurationProperties("llm")
public record OpenAiCompatibleProperties(String baseUrl, String model, String apiKey,
                                         Duration connectTimeout, Duration readTimeout) {
    public OpenAiCompatibleProperties {
        Assert.hasText(baseUrl, "缺少 LLM_BASE_URL");
        Assert.hasText(model, "缺少 LLM_MODEL");
        Assert.hasText(apiKey, "缺少 LLM_API_KEY");
        Assert.isTrue(apiKey.chars().allMatch(c -> c > 32 && c < 127), "LLM_API_KEY 格式无效");
        Assert.isTrue(connectTimeout != null && connectTimeout.toMillis() > 0, "LLM_CONNECT_TIMEOUT 至少为 1ms");
        Assert.isTrue(readTimeout != null && readTimeout.toMillis() > 0, "LLM_READ_TIMEOUT 至少为 1ms");
        baseUrl = baseUrl.strip().replaceFirst("/+$", "");
        try {
            URI uri = new URI(baseUrl);
            Assert.isTrue(("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null && uri.getQuery() == null
                    && uri.getFragment() == null, "LLM_BASE_URL 需要 HTTP(S) 基础地址");
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException("LLM_BASE_URL 格式无效");
        }
    }

    @Override
    public String toString() {
        return "OpenAiCompatibleProperties[connectTimeout=" + connectTimeout + ", readTimeout=" + readTimeout + "]";
    }
}
