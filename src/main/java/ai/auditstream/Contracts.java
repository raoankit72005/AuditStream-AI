package ai.auditstream;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT;

final class Contracts {
    record Payment(UUID id, String vendor, BigDecimal amount, String currency) {
        void validate() {
            require(id != null && valid(vendor, 160), "Missing ID or invalid vendor");
            require(amount != null && amount.signum() > 0 && amount.scale() <= 2
                    && amount.compareTo(new BigDecimal("100000000000000")) < 0, "Invalid amount");
            require(currency != null && currency.matches("[A-Z]{3}"), "Expected currency code");
        }
    }

    record Item(String sku, int quantity, BigDecimal unitPrice) {}
    record Order(String number, String vendor, String currency, List<Item> items) {}
    record Receipt(String number, String purchaseOrder, List<Item> items) {}

    record Invoice(String vendor, String number, String date, BigDecimal amount,
                   String currency, String purchaseOrder, String description, List<Item> items) {
        Invoice {
            if (items == null) items = List.of();
        }

        Invoice(String vendor, String number, String date, BigDecimal amount,
                String currency, String purchaseOrder, String description) {
            this(vendor, number, date, amount, currency, purchaseOrder, description, List.of());
        }

        void validate() {
            if (!items.isEmpty()) Procurement.validateItems(items, true);
            new Payment(UUID.randomUUID(), vendor, amount, currency).validate();
            require(valid(number, 100) && valid(description, 600)
                    && purchaseOrder != null && purchaseOrder.length() <= 100, "Incomplete invoice");
            try {
                LocalDate.parse(date);
            } catch (RuntimeException ex) {
                throw invalid("Expected ISO invoice date");
            }
        }
    }

    record Policy(String source, String section, String body) {}
    enum Verdict { VIOLATION, COMPLIANT, UNCERTAIN, IRRELEVANT }
    record Decision(int index, Verdict verdict, String reason) {}
    record Review(List<Decision> decisions) {}
    record Finding(Verdict verdict, String reason, Policy citation) {}

    static boolean valid(String value, int limit) {
        return value != null && !value.isBlank() && value.length() <= limit && !value.contains("\0");
    }

    static void require(boolean ok, String message) {
        if (!ok) throw invalid(message);
    }

    static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(UNPROCESSABLE_CONTENT, message);
    }
}
