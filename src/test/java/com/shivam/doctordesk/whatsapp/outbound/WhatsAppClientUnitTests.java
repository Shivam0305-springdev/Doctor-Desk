package com.shivam.doctordesk.whatsapp.outbound;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.shivam.doctordesk.support.TestJson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises the real RestClient against a local HTTP server standing in for the Graph API.
 */
class WhatsAppClientUnitTests {

    private HttpServer server;
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private final AtomicReference<String> requestBody = new AtomicReference<>();
    private volatile int status;
    private volatile String responseBody;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void respond(HttpExchange exchange) throws IOException {
        path.set(exchange.getRequestURI().getPath());
        auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private WhatsAppClient client() {
        return new WhatsAppClient("test-token", "http://127.0.0.1:" + server.getAddress().getPort() + "/v25.0",
                TestJson.support());
    }

    @Test
    void successReturnsWamid() {
        status = 200;
        responseBody = "{\"messaging_product\":\"whatsapp\",\"messages\":[{\"id\":\"wamid.OUT\"}]}";

        WhatsAppClient.SendResult result = client().send("pnid-1", "{\"to\":\"91\"}");

        assertThat(result).isEqualTo(new WhatsAppClient.SendResult(true, "wamid.OUT", null, null));
        assertThat(path.get()).isEqualTo("/v25.0/pnid-1/messages");
        assertThat(auth.get()).isEqualTo("Bearer test-token");
        assertThat(requestBody.get()).isEqualTo("{\"to\":\"91\"}");
    }

    @Test
    void successWithoutMessagesHasNoWamid() {
        status = 200;
        responseBody = "{\"messaging_product\":\"whatsapp\"}";

        assertThat(client().send("pnid-1", "{}")).isEqualTo(new WhatsAppClient.SendResult(true, null, null, null));
    }

    @Test
    void emptySuccessBodyIsOk() {
        status = 200;
        responseBody = "";

        assertThat(client().send("pnid-1", "{}")).isEqualTo(new WhatsAppClient.SendResult(true, null, null, null));
    }

    @Test
    void graphErrorCodeAndMessageAreReturned() {
        status = 401;
        responseBody = "{\"error\":{\"message\":\"Error validating access token\",\"type\":\"OAuthException\",\"code\":190}}";

        assertThat(client().send("pnid-1", "{}"))
                .isEqualTo(new WhatsAppClient.SendResult(false, null, "190", "Error validating access token"));
    }

    @Test
    void otherGraphErrorIsReturned() {
        status = 400;
        responseBody = "{\"error\":{\"message\":\"Invalid parameter\",\"code\":100}}";

        assertThat(client().send("pnid-1", "{}"))
                .isEqualTo(new WhatsAppClient.SendResult(false, null, "100", "Invalid parameter"));
    }

    @Test
    void nonJsonErrorKeepsHttpStatusAndRawBody() {
        status = 502;
        responseBody = "Bad gateway";

        assertThat(client().send("pnid-1", "{}"))
                .isEqualTo(new WhatsAppClient.SendResult(false, null, "502", "Bad gateway"));
    }

    @Test
    void networkErrorIsReported() {
        WhatsAppClient unreachable = new WhatsAppClient("t", "http://127.0.0.1:1", TestJson.support());

        WhatsAppClient.SendResult result = unreachable.send("pnid-1", "{}");

        assertThat(result.ok()).isFalse();
        assertThat(result.errorCode()).isEqualTo("NETWORK");
        assertThat(result.errorMessage()).isNotBlank();
    }
}
