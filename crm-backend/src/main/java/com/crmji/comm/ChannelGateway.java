package com.crmji.comm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Outbound SMS / WhatsApp seam. {@code crm.channels.provider=log} (default) records the message without sending it and the screens say so; {@code http} POSTs
 * {@code {"channel","to","body"}} as JSON with a bearer token to {@code crm.channels.http.url}, which is what an SMS or WhatsApp Business gateway adapter exposes.
 * E-mail goes through the existing {@code MailProvider}.
 */
@Component
public class ChannelGateway {
    private static final Logger log = LoggerFactory.getLogger(ChannelGateway.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    public record Result(String provider, String reference, boolean delivered) {}

    private final String kind, url, token;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();

    public ChannelGateway(@Value("${crm.channels.provider:log}") String kind, @Value("${crm.channels.http.url:}") String url, @Value("${crm.channels.http.token:}") String token) {
        if (!kind.equals("log") && !kind.equals("http")) throw new IllegalStateException("crm.channels.provider must be log or http");
        if (kind.equals("http") && (url.isBlank() || !url.startsWith("http"))) throw new IllegalStateException("crm.channels.http.url is required when crm.channels.provider=http");
        this.kind = kind; this.url = url; this.token = token;
    }
    public String name() { return kind.equals("http") ? "HTTP_GATEWAY" : "LOG_ONLY"; }
    public boolean delivers() { return kind.equals("http"); }

    /** @throws IllegalStateException when the gateway did not accept the message */
    public Result send(String channel, String to, String body) {
        if (!delivers()) {
            log.info("{} (not delivered, no gateway configured) to={} bytes={}", channel, to, body.length());
            return new Result("LOG_ONLY", "log-" + java.util.UUID.randomUUID(), false);
        }
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("channel", channel, "to", to, "body", body))));
            if (!token.isBlank()) b.header("Authorization", "Bearer " + token);
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() / 100 != 2) throw new IllegalStateException("gateway answered HTTP " + res.statusCode());
            String ref = null;
            try { JsonNode n = JSON.readTree(res.body()); ref = n.path("id").asText(null); } catch (Exception ignored) { /* a gateway may answer with an empty body */ }
            return new Result("HTTP_GATEWAY", ref == null ? "http-" + java.util.UUID.randomUUID() : ref, true);
        } catch (IllegalStateException e) { throw e;
        } catch (Exception e) { throw new IllegalStateException("gateway not reachable: " + e.getClass().getSimpleName(), e); }
    }
}
