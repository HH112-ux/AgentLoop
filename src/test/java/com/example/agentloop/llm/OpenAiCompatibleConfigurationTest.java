package com.example.agentloop.llm;

import com.example.agentloop.model.ChatMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.assertj.core.util.Throwables;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OpenAiCompatibleConfigurationTest {
    private static final String KEY = "placeholder-api-key";
    private static final Map<String, Object> ENABLED = Map.of(
            "LLM_ENABLED", "true", "LLM_BASE_URL", "https://example.invalid/v1/",
            "LLM_MODEL", "example-model", "LLM_API_KEY", KEY);

    private ApplicationContextRunner application(Map<String, Object> variables) {
        return new ApplicationContextRunner()
                .withInitializer(context -> {
                    String name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
                    context.getEnvironment().getPropertySources().replace(name,
                            new SystemEnvironmentPropertySource(name, variables));
                    new ConfigDataApplicationContextInitializer().initialize(context);
                })
                .withUserConfiguration(OpenAiCompatibleClientConfiguration.class, OllamaClientConfiguration.class)
                .withBean(OllamaProperties.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(RestClient.Builder.class, RestClient::builder);
    }

    @Test
    void selectsTheCompatibleClientAndBindsEnvironmentTimeouts() {
        var variables = new HashMap<>(ENABLED);
        variables.put("LLM_CONNECT_TIMEOUT", "750ms");
        variables.put("LLM_READ_TIMEOUT", "8s");
        application(variables).run(context -> {
            assertThat(context).hasSingleBean(LlmClient.class).doesNotHaveBean("ollamaClient");
            assertThat(context.getBean(LlmClient.class)).isInstanceOf(OpenAiCompatibleClient.class);
            var properties = context.getBean(OpenAiCompatibleProperties.class);
            assertThat(properties.baseUrl()).isEqualTo("https://example.invalid/v1");
            assertThat(properties.model()).isEqualTo("example-model");
            assertThat(properties.apiKey()).isEqualTo(KEY);
            assertThat(properties.toString()).doesNotContain(KEY);
            assertThat(properties.connectTimeout()).isEqualTo(Duration.ofMillis(750));
            assertThat(properties.readTimeout()).isEqualTo(Duration.ofSeconds(8));
        });
    }

    @Test
    void selectsTheFakeWithoutAnApiKeyInTheOfflineConfiguration() {
        var fake = new FakeLlmClient("offline");
        application(Map.of()).withBean("fakeModel", LlmClient.class, () -> fake).run(context -> {
            assertThat(context).doesNotHaveBean(OpenAiCompatibleProperties.class).hasBean("ollamaClient");
            LlmClient selected = context.getBean(LlmClient.class);
            assertThat(selected).isSameAs(fake);
            assertThat(selected.chat(List.of(new ChatMessage("user", "你好")))).isEqualTo("offline");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"LLM_BASE_URL", "LLM_MODEL", "LLM_API_KEY"})
    void rejectsMissingConfigurationAtStartup(String variable) {
        var variables = new HashMap<>(ENABLED);
        variables.remove(variable);
        application(variables).run(context -> assertStartupFailure(context, "缺少 " + variable));
    }

    @Test
    void ordinarySpringPropertiesCannotSupplyTheApiKey() {
        var variables = new HashMap<>(ENABLED);
        variables.remove("LLM_API_KEY");
        application(variables).withPropertyValues("llm.api-key=" + KEY)
                .run(context -> assertStartupFailure(context, "请通过环境变量 LLM_API_KEY 配置密钥"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LLM_CONNECT_TIMEOUT", "LLM_READ_TIMEOUT"})
    void rejectsUnboundedTimeouts(String variable) {
        var variables = new HashMap<>(ENABLED);
        variables.put(variable, "0s");
        application(variables).run(context -> assertStartupFailure(context, variable + " 至少为 1ms"));
    }

    private void assertStartupFailure(AssertableApplicationContext context, String message) {
        assertThat(context).hasFailed();
        Throwable failure = context.getStartupFailure();
        assertThat(failure).hasRootCauseMessage(message);
        assertThat(Throwables.getStackTrace(failure)).doesNotContain(KEY);
    }
}
