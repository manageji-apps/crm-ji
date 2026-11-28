package com.crmji.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Provider seam (SRS 9.2): CRM modules never talk to a model directly, so a local or hosted model can be swapped by configuration. */
public interface AiProvider {
    String name();
    String model();
    /** False for the built-in rules provider: it generates nothing, the service falls back to deterministic output. */
    boolean languageModel();
    /** True when prompts stay on infrastructure the customer controls (Ollama, vLLM); false for hosted APIs, which get redacted prompts. */
    boolean local();
    String complete(String system, String user) throws Exception;

    /** Default: no language model is connected. Summaries and suggestions are produced by transparent rules and labelled as such. */
    final class Rules implements AiProvider {
        @Override public String name() { return "rules"; }
        @Override public String model() { return null; }
        @Override public boolean languageModel() { return false; }
        @Override public boolean local() { return true; }
        @Override public String complete(String system, String user) { throw new UnsupportedOperationException("no language model is configured"); }
    }

    /** Any server that speaks the OpenAI chat-completions protocol: Ollama, vLLM, LM Studio, or a hosted API. */
    final class OpenAiCompatible implements AiProvider {
        private static final ObjectMapper JSON = new ObjectMapper();
        private final String name, baseUrl, model, apiKey;
        private final boolean local;
        private final Duration timeout;
        private final HttpClient http;

        public OpenAiCompatible(String name, String baseUrl, String model, String apiKey, boolean local, Duration timeout) {
            this.name = name; this.baseUrl = baseUrl.replaceAll("/+$", ""); this.model = model; this.apiKey = apiKey; this.local = local; this.timeout = timeout;
            this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
        }
        @Override public String name() { return name; }
        @Override public String model() { return model; }
        @Override public boolean languageModel() { return true; }
        @Override public boolean local() { return local; }
        @Override public String complete(String system, String user) throws Exception {
            String body = JSON.writeValueAsString(Map.of("model", model, "temperature", 0.2, "max_tokens", 700,
                "messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user))));
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions")).timeout(timeout)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
            if (apiKey != null && !apiKey.isBlank()) rb.header("Authorization", "Bearer " + apiKey);
            HttpResponse<String> res = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() / 100 != 2) throw new IllegalStateException("model server answered HTTP " + res.statusCode());
            JsonNode text = JSON.readTree(res.body()).at("/choices/0/message/content");
            if (!text.isTextual() || text.asText().isBlank()) throw new IllegalStateException("model server returned no text");
            return text.asText();
        }
    }
}
