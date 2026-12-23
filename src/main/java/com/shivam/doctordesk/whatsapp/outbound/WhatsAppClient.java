package com.shivam.doctordesk.whatsapp.outbound;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.shivam.doctordesk.common.JsonSupport;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Calls the Meta Graph API. The pilot uses one global token; multi-tenant mode will use one token per clinic
 * (stored as an encrypted clinic field) and send() will receive the token as a parameter.
 */
@Component
public class WhatsAppClient {

    private static final Logger LOG = LoggerFactory.getLogger(WhatsAppClient.class);

    public record SendResult(boolean ok, String wamid, String errorCode, String errorMessage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SendResponse(List<Sent> messages) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Sent(String id) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GraphError(Err error) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Err(Integer code, String message, String type) {
    }

    private final RestClient client;
    private final JsonSupport json;

    public WhatsAppClient(@Value("${whatsapp.api.access-token}") String accessToken,
                          @Value("${whatsapp.api.base-url:https://graph.facebook.com/v25.0}") String baseUrl,
                          JsonSupport json) {
        this.json = json;
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.client = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .build();
    }

    public SendResult send(String phoneNumberId, String jsonBody) {
        try {
            String resp = client.post()
                    .uri("/{id}/messages", phoneNumberId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(jsonBody)
                    .retrieve()
                    .body(String.class);

            if (resp == null || resp.isBlank()) {
                return new SendResult(true, null, null, null);
            }
            SendResponse parsed = json.fromJson(resp, SendResponse.class);
            String wamid = (parsed.messages() == null || parsed.messages().isEmpty())
                    ? null : parsed.messages().get(0).id();
            return new SendResult(true, wamid, null, null);

        } catch (RestClientResponseException e) {
            String code = String.valueOf(e.getStatusCode().value());
            String message = e.getResponseBodyAsString();
            try {
                GraphError ge = json.fromJson(message, GraphError.class);
                if (ge != null && ge.error() != null) {
                    code = String.valueOf(ge.error().code());
                    message = ge.error().message();
                }
            } catch (Exception ignored) {
                // The body is not JSON; retain the raw text
            }
            if ("190".equals(code)) {
                LOG.error("WhatsApp access token invalid/expired (code 190). Configure a new token.");
            } else {
                LOG.warn("WhatsApp send failed code={} message={}", code, message);
            }
            return new SendResult(false, null, code, message);

        } catch (Exception e) {
            LOG.error("WhatsApp send error", e);
            return new SendResult(false, null, "NETWORK", e.getClass().getSimpleName());
        }
    }
}
