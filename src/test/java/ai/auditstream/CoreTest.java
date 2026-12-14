package ai.auditstream;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static ai.auditstream.Contracts.*;
import static org.junit.jupiter.api.Assertions.*;

class CoreTest {
    @Test void pdfTextAndInvalidInput() throws Exception {
        var text = InvoiceReader.read(Files.readAllBytes(Path.of("demo/invoice.pdf")), false).text();
        assertTrue(text.contains("INV-042"));
        assertThrows(ResponseStatusException.class, () -> InvoiceReader.read(new byte[0], false));
    }

    @Test void pythonAndJavaScoringAgree() throws Exception {
        try (var model = new RiskModel()) {
            var metrics = new tools.jackson.databind.ObjectMapper().readTree(Files.readString(Path.of("ml/metrics.json")));
            var prediction = model.predict(new RiskModel.History(4,2,7,60,true));
            assertEquals(metrics.at("/xgboost/example").asDouble(), prediction.supplierScore(), 1e-6);
            assertEquals(metrics.at("/vae/example").asDouble(), prediction.anomaly(), 1e-6);
            assertEquals(metrics.at("/xgboost/threshold").asDouble(), prediction.supplierThreshold(), 1e-6);
            var s = prediction.shap();
            double margin = s.baseLogOdds()+s.earlierCount()+s.relativeAmount()+s.gapDays()+s.spanDays()+s.wholeUnits();
            assertEquals(prediction.supplierScore(), 1/(1+Math.exp(-margin)), 1e-5);
        }
    }

    @Test void citationMustExistAndBeUnique() {
        var policy = new Policy("Procurement", "4.2", "A purchase order is required.");
        var decision = new Decision(0, Verdict.VIOLATION, "PO missing");
        var result = Intelligence.cite(new Review(List.of(decision)), List.of(policy));
        assertEquals(policy, result.getFirst().citation());
        assertThrows(ResponseStatusException.class, () ->
                Intelligence.cite(new Review(List.of(decision, decision)), List.of(policy)));
        assertThrows(ResponseStatusException.class, () ->
                Intelligence.cite(new Review(List.of(decision)), List.of()));
    }

    @Test void policyChunksPreservePageAndSection() {
        var parts = Manuals.split("Rules", 7, "Section 2 Orders\n" + "Rule. ".repeat(300)
                + "\nSection 3 Receipts\nRequire proof of delivery.");
        assertTrue(parts.size() >= 3);
        assertTrue(parts.stream().allMatch(p -> p.section().contains("p.7") && p.body().length() <= 1000));
        assertTrue(parts.getLast().section().contains("Section 3"));
        assertTrue(parts.getLast().body().endsWith("proof of delivery."));
    }

    @Test void rejectAmbiguousItems() {
        var line = new Item("Desk", 1, java.math.BigDecimal.TEN);
        assertThrows(ResponseStatusException.class, () -> Procurement.validateItems(
                List.of(line, new Item(" DESK ", 2, java.math.BigDecimal.ONE)), true));
        assertThrows(ResponseStatusException.class, () -> Procurement.validateItems(
                List.of(new Item("Desk", -1, null)), false));
    }

    @Test void invalidMoney() {
        for (String amount : List.of("0", "-1", "2.001", "100000000000000")) {
            var payment = new Payment(UUID.randomUUID(), "Vendor", new java.math.BigDecimal(amount), "INR");
            assertThrows(ResponseStatusException.class, payment::validate);
        }
    }
}
