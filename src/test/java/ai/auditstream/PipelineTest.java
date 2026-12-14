package ai.auditstream;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.http.MediaType.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"logging.level.root=WARN", "spring.ai.retry.max-attempts=1"})
@EmbeddedKafka(partitions = 3, bootstrapServersProperty = "spring.kafka.bootstrap-servers")
@EnabledIfEnvironmentVariable(named = "PIPELINE_TEST", matches = "true")
class PipelineTest {
    @LocalServerPort int port;
    static HttpServer stub;
    static final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void ollama(DynamicPropertyRegistry props) throws IOException {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            var input = json.readTree(exchange.getRequestBody());
            String model = input.path("model").asString();
            Object response;
            if (model.equals("nomic-embed-text")) {
                float[] vector = new float[768];
                vector[0] = 1;
                response = Map.of("model", model, "embeddings", List.of(vector));
            } else if ((model.equals("qwen2.5:7b") ||
                    (model.equals("qwen2.5vl:7b") && input.at("/messages/1/images/0").asString("").length() > 100))
                    && input.path("format").isObject()) {
                boolean extraction = input.toString().contains("Extract a single invoice");
                Object output = extraction
                    ? new Contracts.Invoice("Meridian Office Supplies", "INV-042", "2026-11-01",
                        java.math.BigDecimal.valueOf(120000), "INR", "", "Office chairs")
                    : new Contracts.Review(List.of(new Contracts.Decision(0,
                        Contracts.Verdict.VIOLATION, "Missing purchase order")));
                response = Map.of("model", model, "done", true, "message",
                        Map.of("role", "assistant", "content", json.writeValueAsString(output)));
            } else {
                exchange.sendResponseHeaders(400, -1);
                exchange.close();
                return;
            }
            byte[] body = json.writeValueAsString(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();
        props.add("spring.ai.ollama.base-url", () -> "http://127.0.0.1:" + stub.getAddress().getPort());
    }

    @AfterAll static void close() {
        if (stub != null) stub.stop(0);
    }

    @Test void invoiceAndVelocity() throws Exception {
        var http = RestClient.create("http://localhost:" + port + "/api");
        String clause = "Invoices above INR 50000 must list a purchase order.";
        http.post().uri("/policies").contentType(APPLICATION_JSON)
                .body(new Contracts.Policy("Example", "4.2", clause)).retrieve().toBodilessEntity();
        var parts = new LinkedMultiValueMap<String, Object>();
        // Vary trailing whitespace so repeated runs exercise extraction even on a reused test DB.
        var pdf = java.nio.file.Files.readAllBytes(Path.of("demo/invoice.pdf"));
        var suffix = Long.toBinaryString(System.nanoTime()).replace('0', ' ').replace('1', '\t').getBytes();
        var content = Arrays.copyOf(pdf, pdf.length + suffix.length);
        System.arraycopy(suffix, 0, content, pdf.length, suffix.length);
        parts.add("file", new ByteArrayResource(content) {
            @Override public String getFilename() { return "invoice.pdf"; }
        });
        var invoice = http.post().uri("/invoices").contentType(MULTIPART_FORM_DATA)
                .body(parts).retrieve().body(JsonNode.class);
        assertEquals(clause, invoice.at("/invoice/findings/0/citation/body").asString());
        var id = invoice.get("id").asString();
        var replay = http.post().uri("/invoices").contentType(MULTIPART_FORM_DATA)
                .body(parts).retrieve().body(JsonNode.class);
        assertEquals(id, replay.get("id").asString());
        await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> {
            var result = http.get().uri("/events/" + id).retrieve().body(JsonNode.class);
            assertTrue(result.at("/risk/flags").toString().contains("HIGH_VALUE_INR"));
            assertTrue(result.at("/risk/modelScore").isNumber());
        });
        for (boolean handwriting : new boolean[]{false, true}) {
            var scan = new LinkedMultiValueMap<String, Object>();
            var image = ScanTest.picture(handwriting ? "png" : "jpg");
            // Preserve a unique file digest when reusing the integration database.
            var unique = new java.io.ByteArrayOutputStream();
            unique.write(image);
            unique.write(UUID.randomUUID().toString().getBytes());
            scan.add("file", new ByteArrayResource(unique.toByteArray()) {
                @Override public String getFilename() { return "scan"; }
            });
            String uri = "/invoices?handwritten=" + handwriting;
            var draft = http.post().uri(uri).contentType(MULTIPART_FORM_DATA)
                    .body(scan).retrieve().body(JsonNode.class);
            assertEquals("REVIEW_REQUIRED", draft.get("status").asString());
            assertEquals(handwriting ? "VISION" : "OCR", draft.get("method").asString());
            assertFalse(draft.has("id"));
            var corrected = new Contracts.Invoice("Meridian Office Supplies", "NEW-43", "2026-11-01",
                    java.math.BigDecimal.valueOf(130000), "INR", "", "Office chairs");
            scan.add("reviewed", corrected);
            var accepted = http.post().uri(uri).contentType(MULTIPART_FORM_DATA)
                    .body(scan).retrieve().body(JsonNode.class);
            assertEquals(130000, accepted.get("amount").asInt());
            assertEquals("NEW-43", accepted.at("/invoice/number").asString());
        }
        String vendor = UUID.randomUUID().toString();
        for (int i = 1; i <= 5; i++) {
            var payment = new Contracts.Payment(UUID.randomUUID(), vendor,
                    java.math.BigDecimal.valueOf(i == 5 ? 500 : 10), "INR");
            for (int retry = 0; retry < 2; retry++)
                http.post().uri("/events").contentType(APPLICATION_JSON).body(payment).retrieve().toBodilessEntity();
            int expected = i;
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                var result = http.get().uri("/events/" + payment.id()).retrieve().body(JsonNode.class);
                assertEquals(expected, result.at("/risk/count60s").asInt(0));
                if (expected == 5) {
                    assertTrue(result.at("/risk/flags").toString().contains("HIGH_VELOCITY"));
                    assertTrue(result.at("/risk/flags").toString().contains("AMOUNT_SPIKE"));
                }
            });
        }
    }
}
