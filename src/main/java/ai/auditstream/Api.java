package ai.auditstream;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;
import org.springframework.http.ResponseEntity;
import static ai.auditstream.Contracts.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
class Api {
    private final Intelligence ai;
    private final Ledger ledger;

    Api(Intelligence ai, Ledger ledger) {
        this.ai = ai;
        this.ledger = ledger;
    }

    @PostMapping("/policies")
    Map<String, UUID> policy(@RequestBody Policy policy) {
        return Map.of("id", ai.index(policy));
    }

    @PostMapping("/invoices")
    ResponseEntity<?> upload(@RequestParam("file") MultipartFile file,
                             @RequestParam(defaultValue = "false") boolean handwritten,
                             @RequestPart(required = false) Invoice reviewed) throws IOException, NoSuchAlgorithmException {
        byte[] bytes = file.getBytes();
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var previous = ledger.existing(digest);
        if (previous.isPresent()) return ResponseEntity.accepted().body(ledger.get(previous.get()));
        var input = InvoiceReader.read(bytes, handwritten);
        Invoice invoice = reviewed == null ? ai.extract(input) : reviewed;
        if (input.review() && reviewed == null) {
            return ResponseEntity.ok(Map.of("status", "REVIEW_REQUIRED", "draft", invoice,
                    "method", handwritten ? "VISION" : "OCR"));
        }
        require(input.review() || reviewed == null, "Reviewed fields only apply to scans and images");
        invoice.validate();
        UUID id = ledger.save(digest, invoice, ai.audit(invoice));
        return ResponseEntity.accepted().body(ledger.get(id));
    }

    @PostMapping("/events")
    @ResponseStatus(ACCEPTED)
    JsonNode submit(@RequestBody Payment payment) {
        return ledger.get(ledger.submit(payment));
    }

    @GetMapping("/events/{id}")
    JsonNode status(@PathVariable UUID id) {
        return ledger.get(id);
    }
}
