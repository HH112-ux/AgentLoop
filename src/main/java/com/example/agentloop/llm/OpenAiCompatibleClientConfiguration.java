package com.example.agentloop.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "llm", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(OpenAiCompatibleProperties.class)
public class OpenAiCompatibleClientConfiguration {
    @Bean
    @Fallback
    OpenAiCompatibleClient openAiCompatibleClient(RestClient.Builder builder, ObjectMapper mapper,
                                                 OpenAiCompatibleProperties properties, ConfigurableEnvironment env) {
        // 绑定值可能来自命令行或配置文件，只有与环境变量一致的值才可用于认证。
        var system = env.getPropertySources().get(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        Assert.state(system != null && properties.apiKey().equals(system.getProperty("LLM_API_KEY")),
                "请通过环境变量 LLM_API_KEY 配置密钥");

        HttpClient http = HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(properties.readTimeout());
        RestClient client = builder.requestFactory(factory)
                .baseUrl(properties.baseUrl())
                .defaultHeaders(headers -> headers.setBearerAuth(properties.apiKey()))
                .build();
        return new OpenAiCompatibleClient(client, mapper, properties.model());
    }
}
