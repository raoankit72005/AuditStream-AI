package ai.auditstream;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;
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
    @ResponseStatus(ACCEPTED)
    JsonNode upload(@RequestParam("file") MultipartFile file) throws IOException, NoSuchAlgorithmException {
        byte[] bytes = file.getBytes();
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        UUID id = ledger.existing(digest).orElseGet(() -> {
            var invoice = ai.extract(bytes);
            return ledger.save(digest, invoice, ai.audit(invoice));
        });
        return ledger.get(id);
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
