package kata.ledger;

import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** The tests talk to the running service over HTTP, like any client would. */
final class Client {
    record Answer(int status, boolean replayed, Map<String, Object> body) {
        String text(String field) {
            return String.valueOf(body.get(field));
        }
    }

    private final RestClient http;

    Client(int port) {
        this.http = RestClient.builder().baseUrl("http://127.0.0.1:" + port).build();
    }

    Answer transfer(String key, String from, String to, long amount) {
        return send(key, "{\"from\":\"" + from + "\",\"to\":\"" + to + "\",\"amount\":" + amount + "}");
    }

    @SuppressWarnings("unchecked")
    Answer send(String key, String json) {
        var request = http.post().uri("/api/transfers").contentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            request = request.header("Idempotency-Key", key);
        }
        return request.body(json).exchange((asked, response) -> new Answer(response.getStatusCode().value(),
                "true".equals(response.getHeaders().getFirst("Idempotent-Replayed")), response.bodyTo(Map.class)));
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> audit() {
        return http.get().uri("/api/audit").retrieve().body(Map.class);
    }

    long number(String auditField) {
        return ((Number) audit().get(auditField)).longValue();
    }
}
