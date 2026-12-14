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

    private final Procurement procurement;
    private final Manuals manuals;

    Api(Intelligence ai, Ledger ledger, Procurement procurement, Manuals manuals) {
        this.procurement = procurement;
        this.manuals = manuals;
        this.ai = ai;
        this.ledger = ledger;
    }

    @PostMapping("/policies")
    Map<String, UUID> policy(@RequestBody Policy policy) {
        return Map.of("id", ai.index(policy));
    }

    @PostMapping("/policies/import")
    Map<String,Object> manual(@RequestParam String source, @RequestParam MultipartFile file) throws IOException {
        return manuals.ingest(source, file.getBytes());
    }

    @PostMapping("/orders")
    @ResponseStatus(CREATED)
    Order order(@RequestBody Order order) {
        procurement.order(order);
        return order;
    }

    @PostMapping("/receipts")
    @ResponseStatus(CREATED)
    Receipt receive(@RequestBody Receipt receipt) {
        procurement.receive(receipt);
        return receipt;
    }

    @PostMapping("/procurement/draft")
    Object draft(@RequestParam String type, @RequestParam MultipartFile file) throws IOException {
        String text = InvoiceReader.read(file.getBytes(), false).text();
        require(!text.isBlank(), "No readable procurement text");
        String prompt = "Extract exact SKU or item name and integer quantities. Never guess missing values. ";
        return switch (type) {
            case "orders" -> ai.ask(Order.class, prompt + "Read purchase order number, vendor, ISO currency and unit prices.", text);
            case "receipts" -> ai.ask(Receipt.class, prompt + "Read goods receipt number, purchase order and delivered quantities. Set unitPrice to zero.", text);
            default -> throw invalid("Expected orders or receipts");
        };
    }

    @PostMapping("/invoices")
    ResponseEntity<?> upload(@RequestParam("file") MultipartFile file,
                             @RequestParam(defaultValue = "false") boolean handwritten,
                             @RequestParam(defaultValue = "false") boolean review,
                             @RequestPart(required = false) Invoice reviewed) throws IOException, NoSuchAlgorithmException {
        byte[] bytes = file.getBytes();
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var previous = ledger.existing(digest);
        if (previous.isPresent()) return ResponseEntity.accepted().body(ledger.get(previous.get()));
        var input = InvoiceReader.read(bytes, handwritten);
        Invoice invoice = reviewed == null ? ai.extract(input) : reviewed;
        if ((review || input.review()) && reviewed == null) {
            return ResponseEntity.ok(Map.of("status", "REVIEW_REQUIRED", "draft", invoice,
                    "method", handwritten ? "VISION" : input.review() ? "OCR" : "TEXT"));
        }
        require(input.review() || review || reviewed == null, "Enable review to submit corrected fields");
        invoice.validate();
        UUID id = ledger.save(digest, invoice, ai.audit(invoice),
                ai.vector("search_document: " + invoice.description()));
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
