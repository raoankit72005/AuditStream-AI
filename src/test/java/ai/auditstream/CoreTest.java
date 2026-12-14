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

    @Test void modelRespondsToVelocityAndSpike() throws Exception {
        try (var model = new RiskModel()) {
            assertTrue(model.predict(1, 1, 4) < 0.7);
            assertTrue(model.predict(5, 8, 4) > 0.7);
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

    @Test void invalidMoney() {
        for (String amount : List.of("0", "-1", "2.001", "100000000000000")) {
            var payment = new Payment(UUID.randomUUID(), "Vendor", new java.math.BigDecimal(amount), "INR");
            assertThrows(ResponseStatusException.class, payment::validate);
        }
    }
}
