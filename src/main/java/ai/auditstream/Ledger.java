package ai.auditstream;

import java.time.LocalDate;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static ai.auditstream.Contracts.*;
import static org.springframework.http.HttpStatus.*;

@Service
class Ledger {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    Ledger(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional
    public UUID submit(Payment p) {
        p.validate();
        String name = p.vendor().strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        Long vendor = db.queryForObject("""
            INSERT INTO vendors(name) VALUES (?) ON CONFLICT(name)
            DO UPDATE SET name=excluded.name RETURNING id
            """, Long.class, name);
        int inserted = db.update("""
            INSERT INTO events(id,vendor_id,amount,currency) VALUES (?,?,?,?)
            ON CONFLICT(id) DO NOTHING
            """, p.id(), vendor, p.amount(), p.currency());
        if (inserted == 0 && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM events WHERE id=? AND vendor_id=? AND amount=? AND currency=?)
                """, Boolean.class, p.id(), vendor, p.amount(), p.currency())))
            throw new ResponseStatusException(CONFLICT, "Event ID already has different data");
        return p.id();
    }

    Optional<UUID> existing(String digest) {
        return db.queryForList("SELECT event_id FROM invoices WHERE pdf_sha256=?", UUID.class, digest)
                .stream().findFirst();
    }

    @Transactional
    public UUID save(String digest, Invoice invoice, List<Finding> findings) {
        db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", digest);
        return existing(digest).orElseGet(() -> {
            UUID id = submit(new Payment(UUID.randomUUID(), invoice.vendor(), invoice.amount(), invoice.currency()));
            db.update("""
                INSERT INTO invoices(event_id,number,issued,purchase_order,description,pdf_sha256,findings)
                VALUES (?,?,?,?,?,?,?::jsonb)
                """, id, invoice.number(), LocalDate.parse(invoice.date()), invoice.purchaseOrder(),
                    invoice.description(), digest, json.writeValueAsString(findings));
            return id;
        });
    }

    JsonNode get(UUID id) {
        var result = db.queryForList("""
            SELECT jsonb_build_object(
              'id',e.id,'vendor',v.name,'currency',currency,'amount',amount,
              'createdAt',created_at,'scoredAt',scored_at,'risk',result,
              'status',CASE WHEN result IS NULL THEN 'PENDING' ELSE 'SCORED' END,
              'invoice',to_jsonb(i)-'event_id'-'pdf_sha256')::text
            FROM events e JOIN vendors v ON v.id=e.vendor_id
            LEFT JOIN invoices i ON i.event_id=e.id WHERE e.id=?
            """, String.class, id);
        if (result.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "Unknown event");
        return json.readTree(result.getFirst());
    }
}
