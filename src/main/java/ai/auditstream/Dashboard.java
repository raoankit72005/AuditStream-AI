package ai.auditstream;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
class Dashboard {
    private final JdbcTemplate db;

    Dashboard(JdbcTemplate db) { this.db = db; }

    private static final String PERIOD = """
            created_at >= (date_trunc('day', now() AT TIME ZONE 'UTC') - (? - 1) * interval '1 day') AT TIME ZONE 'UTC'
            """;

    @GetMapping("/overview")
    Map<String,Object> overview(@RequestParam(defaultValue="30") int days) {
        Contracts.require(days>=1 && days<=365, "Invalid reporting period");
        var trend = db.queryForList("""
            SELECT (created_at AT TIME ZONE 'UTC')::date::text AS day,count(*) AS total,
                   count(*) FILTER(WHERE flagged) AS flagged
            FROM audit_records WHERE
            """ + PERIOD + " GROUP BY 1 ORDER BY 1",days);
        var totals = db.queryForMap("""
            SELECT count(*) AS total,count(DISTINCT vendor) AS vendors,
                   count(*) FILTER(WHERE state='CLEAR') AS clear,
                   count(*) FILTER(WHERE state='OPEN') AS open,
                   count(*) FILTER(WHERE state='RESOLVED') AS resolved,
                   count(*) FILTER(WHERE state='PENDING') AS pending
            FROM audit_records WHERE
            """ + PERIOD,days);
        return Map.of("totals",totals,"trend",trend,"today",java.time.LocalDate.now(java.time.ZoneOffset.UTC),
                "backlog",db.queryForObject("SELECT count(*) FROM audit_records WHERE state='OPEN'",Long.class));
    }

    @GetMapping("/records")
    Map<String,Object> records(@RequestParam(defaultValue="") String q,
            @RequestParam(defaultValue="") String state,@RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="0") int days,@RequestParam(defaultValue="10") int limit) {
        Contracts.require(q.length()<=120 && page>=0 && limit>0 && limit<=100 && days>=0 && days<=365,
                "Invalid filters");
        String filter = """
                WHERE (?='' OR state=?) AND strpos(lower(vendor||' '||coalesce(number,'')||' '||id::text),lower(?))>0
                AND (?=0 OR
                """ + PERIOD + ")";
        long total = db.queryForObject("SELECT count(*) FROM audit_records "+filter,Long.class,state,state,q,days,days);
        var items = db.queryForList("SELECT * FROM audit_records "+filter+
                " ORDER BY created_at DESC,id LIMIT ? OFFSET ?",state,state,q,days,days,limit,(long)page*limit);
        return Map.of("total",total,"items",items);
    }

    @GetMapping("/manuals")
    List<Map<String,Object>> manuals() {
        return db.queryForList("SELECT source,section,body FROM policies ORDER BY source,section");
    }

    @GetMapping("/events/{id}/reviews")
    List<Map<String,Object>> history(@PathVariable UUID id) {
        return db.queryForList("SELECT actor,decision,note,created_at FROM reviews WHERE event_id=? ORDER BY id DESC",id);
    }

    record Decision(String decision,String note) {}
    @PostMapping("/events/{id}/reviews")
    @Transactional
    void review(@PathVariable UUID id,@RequestBody Decision change,Authentication user) {
        Contracts.require(Contracts.valid(change.note(),1000),"Enter a review note (up to 1000 characters)");
        if (db.queryForList("SELECT id FROM events WHERE id=? FOR UPDATE",id).isEmpty())
            throw new ResponseStatusException(NOT_FOUND);
        var state = db.queryForObject("SELECT state FROM audit_records WHERE id=?",String.class,id);
        boolean valid = ("OPEN".equals(state) && "RESOLVED".equals(change.decision()))
                || ("RESOLVED".equals(state) && "OPEN".equals(change.decision()));
        if (!valid) throw new ResponseStatusException(CONFLICT,"Review status changed. Refresh the record.");
        db.update("INSERT INTO reviews(event_id,actor,decision,note) VALUES (?,?,?,?)",
                id,user.getName(),change.decision(),change.note().strip());
        Access.log(db,user.getName(),"RESOLVED".equals(change.decision())?"Resolved review":"Reopened review",id.toString());
    }
}
