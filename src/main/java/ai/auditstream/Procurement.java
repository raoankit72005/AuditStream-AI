package ai.auditstream;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static ai.auditstream.Contracts.*;
import static org.springframework.http.HttpStatus.*;

@Service
class Procurement {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    Procurement(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    static String key(String text) {
        return text.strip().toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    static void validateItems(List<Item> items, boolean priced) {
        require(items != null && !items.isEmpty() && items.size() <= 100, "Expected 1-100 line items");
        Set<String> keys = new HashSet<>();
        for (var line : items) {
            require(line != null && valid(line.sku(), 120) && keys.add(key(line.sku()))
                    && line.quantity() > 0, "Supply unique SKUs and positive whole quantities");
            var price = line.unitPrice();
            if (priced) require(price != null && price.signum() >= 0 && price.scale() <= 2
                    && price.precision() - price.scale() <= 14, "Invalid unit price");
        }
    }

    void order(Order order) {
        require(valid(order.number(), 100) && valid(order.vendor(), 160)
                && order.currency() != null && order.currency().matches("[A-Z]{3}"), "Invalid order");
        validateItems(order.items(), true);
        if (db.update("INSERT INTO purchase_orders VALUES (?,?,?,?::jsonb) ON CONFLICT DO NOTHING",
                key(order.number()), key(order.vendor()), order.currency(), json.writeValueAsString(order.items())) == 0)
            throw new ResponseStatusException(CONFLICT, "Purchase order already exists");
    }

    @Transactional
    public void receive(Receipt receipt) {
        require(valid(receipt.number(), 100) && valid(receipt.purchaseOrder(), 100), "Invalid receipt");
        validateItems(receipt.items(), false);
        String po = key(receipt.purchaseOrder());
        var rows = lockedOrder(po);
        require(!rows.isEmpty(), "Unknown purchase order");
        var ordered = items(rows.getFirst().get("items").toString());
        for (var item : receipt.items())
            require(ordered.containsKey(key(item.sku())), "Receipt SKU missing from order");
        if (db.update("INSERT INTO goods_receipts VALUES (?,?,?::jsonb) ON CONFLICT DO NOTHING",
                key(receipt.number()), po, json.writeValueAsString(receipt.items())) == 0)
            throw new ResponseStatusException(CONFLICT, "Goods receipt already exists");
    }

    private List<Map<String,Object>> lockedOrder(String po) {
        return db.queryForList("SELECT * FROM purchase_orders WHERE number=? FOR UPDATE", po);
    }

    private Map<String,Item> items(String data) {
        Map<String,Item> lines = new HashMap<>();
        for (var item : json.readValue(data, Item[].class)) lines.put(key(item.sku()), item);
        return lines;
    }

    private Map<String,Long> totals(String query, String po) {
        Map<String,Long> totals = new HashMap<>();
        for (String data : db.queryForList(query, String.class, po))
            items(data).forEach((sku,line) -> totals.merge(sku, (long)line.quantity(), Long::sum));
        return totals;
    }

    record Comparison(String sku, int ordered, long received, long previouslyMatched, int billed,
                      BigDecimal agreedPrice, BigDecimal billedPrice) {}
    record Match(String status, List<String> issues, List<Comparison> lines) {}
    record Candidate(UUID eventId, String number, double similarity) {}
    record Checks(Match threeWay, List<Candidate> duplicates, Set<String> flags) {}

    Match match(Invoice invoice) {
        String po = key(invoice.purchaseOrder());
        if (po.isEmpty()) return new Match("INCOMPLETE", List.of("NO_PO_REFERENCE"), List.of());
        var rows = lockedOrder(po);
        if (rows.isEmpty()) return new Match("INCOMPLETE", List.of("UNKNOWN_PO"), List.of());
        var order = rows.getFirst();
        var ordered = items(order.get("items").toString());
        var received = totals("SELECT items::text FROM goods_receipts WHERE purchase_order=?", po);
        var prior = totals("""
                SELECT items::text FROM invoices WHERE purchase_order=?
                AND checks->'threeWay'->>'status'='MATCHED'
                """, po);
        Set<String> issues = new LinkedHashSet<>();
        List<Comparison> lines = new ArrayList<>();
        if (!key(invoice.vendor()).equals(order.get("vendor"))) issues.add("VENDOR_MISMATCH");
        if (!invoice.currency().equals(order.get("currency"))) issues.add("CURRENCY_MISMATCH");
        if (received.isEmpty()) issues.add("NO_RECEIPT");
        if (invoice.items().isEmpty()) issues.add("MISSING_INVOICE_LINES");
        BigDecimal sum = BigDecimal.ZERO;
        for (Item line : invoice.items()) {
            String sku = key(line.sku());
            var expected = ordered.get(sku);
            sum = sum.add(line.unitPrice().multiply(BigDecimal.valueOf(line.quantity())));
            if (expected == null) {
                issues.add("UNKNOWN_SKU " + sku);
                continue;
            }
            long delivered = received.getOrDefault(sku, 0L);
            long used = prior.getOrDefault(sku, 0L);
            lines.add(new Comparison(sku, expected.quantity(), delivered, used, line.quantity(),
                    expected.unitPrice(), line.unitPrice()));
            if (used + line.quantity() > expected.quantity()) issues.add("OVER_ORDER " + sku);
            if (used + line.quantity() > delivered) issues.add("OVER_RECEIPT " + sku);
            if (expected.unitPrice().compareTo(line.unitPrice()) != 0) issues.add("PRICE_MISMATCH " + sku);
        }
        if (!invoice.items().isEmpty() && sum.compareTo(invoice.amount()) != 0) issues.add("TOTAL_MISMATCH");
        String status = issues.isEmpty() ? "MATCHED" :
                received.isEmpty() || invoice.items().isEmpty() ? "INCOMPLETE" : "MISMATCH";
        return new Match(status, List.copyOf(issues), lines);
    }

    Checks check(Invoice invoice, UUID id, String vector, List<Finding> findings) {
        Match match = match(invoice);
        var candidates = db.query("""
            SELECT i.event_id,i.number,1-(i.semantic <=> ?::vector) AS similarity
            FROM invoices i JOIN events e ON e.id=i.event_id JOIN events current_event ON current_event.id=?
            WHERE e.vendor_id=current_event.vendor_id AND e.currency=current_event.currency
              AND abs(e.amount-current_event.amount) <= current_event.amount*0.02
              AND abs(i.issued - ?::date) <= 14 AND i.semantic IS NOT NULL
              AND (i.semantic <=> ?::vector) <= 0.10
            ORDER BY similarity DESC LIMIT 5
            """, (rs,n) -> new Candidate(rs.getObject(1,UUID.class),rs.getString(2),rs.getDouble(3)),
                vector, id, Date.valueOf(invoice.date()), vector);
        Set<String> flags = new LinkedHashSet<>();
        if (!match.status().equals("MATCHED")) flags.add("THREE_WAY_" + match.status());
        if (!candidates.isEmpty()) flags.add("POSSIBLE_DUPLICATE");
        for (var finding : findings)
            if (finding.verdict() == Verdict.VIOLATION || finding.verdict() == Verdict.UNCERTAIN)
                flags.add("POLICY_" + finding.verdict());
        return new Checks(match, candidates, flags);
    }
}
