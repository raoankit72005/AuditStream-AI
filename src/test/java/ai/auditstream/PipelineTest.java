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
                vector[input.toString().contains("UNRELATED") ? 1 : 0] = 1;
                response = Map.of("model", model, "embeddings", List.of(vector));
            } else if ((model.equals("qwen2.5:7b") ||
                    (model.equals("qwen2.5vl:7b") && input.at("/messages/1/images/0").asString("").length() > 100))
                    && input.path("format").isObject()) {
                boolean extraction = input.toString().contains("Extract a single invoice");
                int count = extraction ? 0 : json.readTree(input.at("/messages/1/content").asString()).path("policies").size();
                Object output = extraction
                    ? new Contracts.Invoice("Meridian Office Supplies", "INV-042", "2026-11-01",
                        java.math.BigDecimal.valueOf(120000), "INR", "", "Office chairs")
                    : new Contracts.Review(java.util.stream.IntStream.range(0,count)
                            .mapToObj(i -> new Contracts.Decision(i, Contracts.Verdict.VIOLATION,
                                    "Missing purchase order")).toList());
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

    @Test void historyUsesOnlyEarlierDaysAndSameCurrency(
            @org.springframework.beans.factory.annotation.Autowired RiskStream stream,
            @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate db) {
        Long vendor = db.queryForObject("INSERT INTO vendors(name) VALUES (?) RETURNING id",
                Long.class, UUID.randomUUID().toString());
        UUID current = UUID.randomUUID();
        // Already-scored rows keep the publisher out of this test.
        for (int i=0; i<5; i++) {
            db.update("""
                INSERT INTO events(id,vendor_id,amount,currency,created_at,result)
                VALUES (?,?,?,?,?::timestamptz,'{}'::jsonb)
                """, i==4 ? current : UUID.randomUUID(),vendor,new int[]{10,30,1000,500,40}[i],
                i==2 ? "EUR" : "USD", "2025-01-" + new String[]{"01","08","09","10","10"}[i]+" 0"+i+":00:00+00");
        }
        assertEquals(new RiskModel.History(2,2,2,9,true), stream.history(current));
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
        assertTrue(invoice.at("/invoice/findings").toString().contains(clause));
        var id = invoice.get("id").asString();
        var replay = http.post().uri("/invoices").contentType(MULTIPART_FORM_DATA)
                .body(parts).retrieve().body(JsonNode.class);
        assertEquals(id, replay.get("id").asString());
        await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> {
            var result = http.get().uri("/events/" + id).retrieve().body(JsonNode.class);
            assertTrue(result.at("/risk/flags").toString().contains("HIGH_VALUE_INR"));
            assertTrue(result.at("/risk/modelScore").isNumber());
        });
        var manual = new LinkedMultiValueMap<String,Object>();
        manual.add("source", "Demo manual");
        manual.add("file", new org.springframework.core.io.FileSystemResource("demo/policy.pdf"));
        for (int repeat=0; repeat<2; repeat++) {
            var indexed = http.post().uri("/policies/import").contentType(MULTIPART_FORM_DATA)
                    .body(manual).retrieve().body(JsonNode.class);
            assertEquals(2, indexed.get("chunks").asInt());
            assertTrue(indexed.at("/sections/1/section").asString().startsWith("PDF p.2"));
        }
        String order = UUID.randomUUID().toString();
        var price = java.math.BigDecimal.valueOf(13000);
        var orderLines = List.of(new Contracts.Item("CHAIR", 12, price));
        http.post().uri("/orders").contentType(APPLICATION_JSON)
                .body(new Contracts.Order(order, order, "INR", orderLines)).retrieve().toBodilessEntity();
        for (int qty : new int[]{4,6}) {
            var receipt = new Contracts.Receipt(order + qty, order,
                    List.of(new Contracts.Item("CHAIR", qty, null)));
            http.post().uri("/receipts").contentType(APPLICATION_JSON).body(receipt).retrieve().toBodilessEntity();
        }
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
            var corrected = new Contracts.Invoice(order, handwriting ? "NEW-44" : "NEW-43", "2026-11-01",
                    java.math.BigDecimal.valueOf(130000), "INR", order, "Office chairs",
                    List.of(new Contracts.Item("CHAIR", 10, price)));
            scan.add("reviewed", corrected);
            var accepted = http.post().uri(uri).contentType(MULTIPART_FORM_DATA)
                    .body(scan).retrieve().body(JsonNode.class);
            assertEquals(130000, accepted.get("amount").asInt());
            var checks = accepted.at("/invoice/checks");
            assertEquals(handwriting ? "MISMATCH" : "MATCHED", checks.at("/threeWay/status").asString());
            assertEquals(10, checks.at("/threeWay/lines/0/received").asInt());
            assertTrue(accepted.at("/invoice/findings").toString().contains("Demo manual"));
            if (handwriting) {
                assertEquals("NEW-43", checks.at("/duplicates/0/number").asString());
                assertTrue(checks.at("/threeWay/issues").toString().contains("OVER_RECEIPT"));
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                    var risk = http.get().uri("/events/" + accepted.get("id").asString())
                            .retrieve().body(JsonNode.class).path("risk");
                    assertTrue(risk.path("flags").toString().contains("POSSIBLE_DUPLICATE"));
                    assertTrue(risk.at("/shapLogOdds/baseLogOdds").isNumber());
                    assertTrue(risk.path("vaeScore").isNumber());
                });
            } else assertTrue(checks.path("duplicates").isEmpty());
        }
        var unrelated = new LinkedMultiValueMap<String,Object>();
        unrelated.add("file",new ByteArrayResource(java.util.Arrays.copyOf(content,content.length+2)) {
            @Override public String getFilename() { return "other.pdf"; }
        });
        unrelated.add("reviewed",new Contracts.Invoice(order, "NEW-45", "2026-11-01",
                java.math.BigDecimal.valueOf(130000), "INR", order, "UNRELATED",
                List.of(new Contracts.Item("CHAIR", 5, java.math.BigDecimal.valueOf(26000)))));
        var other = http.post().uri("/invoices?review=true").contentType(MULTIPART_FORM_DATA)
                .body(unrelated).retrieve().body(JsonNode.class);
        assertTrue(other.at("/invoice/checks/duplicates").isEmpty());
        assertTrue(other.at("/invoice/checks/threeWay/issues").toString().contains("PRICE_MISMATCH"));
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
                assertEquals(0, result.at("/risk/modelInputs/earlierCount").asInt(-1));
                assertEquals("mx-cook-v1", result.at("/risk/modelVersion").asString());
                if (expected == 5) {
                    assertTrue(result.at("/risk/flags").toString().contains("HIGH_VELOCITY"));
                    assertTrue(result.at("/risk/flags").toString().contains("AMOUNT_SPIKE"));
                }
            });
        }
    }
}
