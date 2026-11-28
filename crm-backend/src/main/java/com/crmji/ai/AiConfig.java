package com.crmji.ai;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * crm.ai.provider = rules (default, no model) | local-model (Ollama / vLLM, prompts stay on your servers) | hosted-model (prompts are redacted first).
 * Both model kinds use the OpenAI chat-completions protocol at crm.ai.base-url.
 */
@Configuration
public class AiConfig {
    @Bean AiProvider aiProvider(@Value("${crm.ai.provider:rules}") String kind, @Value("${crm.ai.base-url:}") String baseUrl,
                                @Value("${crm.ai.model:}") String model, @Value("${crm.ai.api-key:}") String apiKey,
                                @Value("${crm.ai.timeout-seconds:30}") int timeout) {
        if ("rules".equals(kind)) return new AiProvider.Rules();
        if (!"local-model".equals(kind) && !"hosted-model".equals(kind)) throw new IllegalStateException("crm.ai.provider must be rules, local-model or hosted-model");
        if (baseUrl.isBlank() || model.isBlank()) throw new IllegalStateException("crm.ai.base-url and crm.ai.model are required for " + kind);
        return new AiProvider.OpenAiCompatible(kind, baseUrl, model, apiKey, "local-model".equals(kind), Duration.ofSeconds(timeout));
    }
}
