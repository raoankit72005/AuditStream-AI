package ai.auditstream;

import ai.onnxruntime.OrtException;
import java.math.BigDecimal;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
class RiskStream {
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final KafkaTemplate<String, String> broker;
    private final RiskModel model;
    private final ObjectMapper json;
    private final RedisScript<String> script =
            RedisScript.of(new ClassPathResource("features.lua"), String.class);

    RiskStream(JdbcTemplate db, StringRedisTemplate redis, KafkaTemplate<String, String> broker,
               RiskModel model, ObjectMapper json) {
        this.db = db;
        this.redis = redis;
        this.broker = broker;
        this.model = model;
        this.json = json;
    }

    // Each committed event doubles as an outbox entry until its score is durable.
    @Scheduled(fixedDelay = 200)
    void publish() {
        var pending = db.queryForList("""
            WITH due AS (
              SELECT id FROM events WHERE result IS NULL AND next_attempt <= now()
              ORDER BY created_at, id LIMIT 100 FOR UPDATE SKIP LOCKED
            )
            UPDATE events e SET next_attempt=now()+interval '30 seconds', attempts=attempts+1
            FROM due WHERE e.id=due.id RETURNING e.id, vendor_id, created_at
            """);
        pending.sort(Comparator.comparing(row -> (java.sql.Timestamp) row.get("created_at")));
        for (var row : pending) {
            broker.send("risk-v1", row.get("vendor_id").toString(), row.get("id").toString())
                    .whenComplete((sent, error) -> {
                        if (error != null) LoggerFactory.getLogger(RiskStream.class)
                                .warn("Publish failed. Event {} remains pending", row.get("id"));
                    });
        }
    }

    // Match the training cutoff: earlier calendar days only, including when a scan is backdated.
    // Do not mix payment and invoice histories or use uploads that arrived after this event.
    RiskModel.History history(UUID id) {
        return db.queryForObject("""
            WITH current_row AS (
                SELECT e.*, i.issued, coalesce(i.issued,(e.created_at AT TIME ZONE 'UTC')::date) AS day
                FROM events e LEFT JOIN invoices i ON i.event_id=e.id WHERE e.id=?
            )
            SELECT n, coalesce(c.amount / mean_amount,1) AS relative,
                   coalesce(c.day-last_day,0) AS gap, coalesce(c.day-first_day,0) AS span,
                   c.amount=trunc(c.amount) AS whole
            FROM current_row c CROSS JOIN LATERAL (
                SELECT count(*) n, avg(p.amount) mean_amount,
                       max(coalesce(i.issued,(p.created_at AT TIME ZONE 'UTC')::date)) last_day,
                       min(coalesce(i.issued,(p.created_at AT TIME ZONE 'UTC')::date)) first_day
                FROM events p LEFT JOIN invoices i ON i.event_id=p.id
                WHERE p.vendor_id=c.vendor_id AND p.currency=c.currency AND p.created_at<c.created_at
                  AND (i.issued IS NULL)=(c.issued IS NULL)
                  AND coalesce(i.issued,(p.created_at AT TIME ZONE 'UTC')::date)<c.day
            ) h
            """, (rs,n) -> new RiskModel.History(rs.getLong("n"),rs.getDouble("relative"),
                    rs.getInt("gap"),rs.getInt("span"),rs.getBoolean("whole")), id);
    }

    record Risk(String modelVersion, float modelScore, float supplierThreshold, RiskModel.History modelInputs,
                int count60s, double amountRatio, long priorCount,
                RiskModel.Shap shapLogOdds, float vaeScore, float vaeThreshold,
                List<String> flags, boolean needsReview, long inferenceMicros) {}

    @KafkaListener(topics = "risk-v1", concurrency = "3")
    @Transactional(rollbackFor = Exception.class)
    public void score(String message) throws OrtException, ml.dmlc.xgboost4j.java.XGBoostError {
        UUID id = UUID.fromString(message);
        var rows = db.queryForList("""
            SELECT vendor_id, amount, currency, EXISTS (
              SELECT 1 FROM invoices a JOIN invoices b ON a.number=b.number
              JOIN events p ON p.id=b.event_id
              WHERE a.event_id=e.id AND p.vendor_id=e.vendor_id AND p.id<>e.id
            ) AS duplicate
            FROM events e WHERE id=? AND result IS NULL FOR UPDATE
            """, id);
        if (rows.isEmpty()) return;
        var row = rows.getFirst();
        var amount = (BigDecimal) row.get("amount");
        String key = "risk:{" + row.get("vendor_id") + ":" + row.get("currency") + "}:";
        String snapshot = redis.execute(script, List.of(key+"window", key+"stats", key+id),
                message, amount.toPlainString());
        var parts = Objects.requireNonNull(snapshot).split(",");
        int count = Integer.parseInt(parts[0]);
        double ratio = Double.parseDouble(parts[1]);
        long prior = Long.parseLong(parts[2]);
        var history = history(id);
        long start = System.nanoTime();
        var prediction = model.predict(history);
        long micros = (System.nanoTime() - start) / 1000;
        float supplierScore = prediction.supplierScore();
        var flags = new ArrayList<String>();
        if (prediction.anomaly() > prediction.threshold()) flags.add("VAE_ANOMALY");
        if (supplierScore >= prediction.supplierThreshold()) flags.add("SUPPLIER_PROXY_ALERT");
        flags.addAll(db.queryForList("""
                SELECT jsonb_array_elements_text(checks->'flags') FROM invoices WHERE event_id=?
                """, String.class, id));
        if (count >= 5) flags.add("HIGH_VELOCITY");
        if (prior >= 3 && ratio >= 4) flags.add("AMOUNT_SPIKE");
        if (Boolean.TRUE.equals(row.get("duplicate"))) flags.add("DUPLICATE_INVOICE_NUMBER");
        if ("INR".equals(row.get("currency")) && amount.compareTo(BigDecimal.valueOf(100000)) >= 0)
            flags.add("HIGH_VALUE_INR");
        var risk = new Risk("mx-cook-v1", supplierScore, prediction.supplierThreshold(), history,
                count, ratio, prior, prediction.shap(), prediction.anomaly(),
                prediction.threshold(), flags, !flags.isEmpty(), micros);
        db.update("UPDATE events SET result=?::jsonb, scored_at=clock_timestamp() WHERE id=?",
                json.writeValueAsString(risk), id);
    }
}
