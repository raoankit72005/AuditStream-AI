package ai.auditstream;

import java.io.IOException;
import java.util.*;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import static ai.auditstream.Contracts.*;

@Service
class Manuals {
    private final JdbcTemplate db;
    private final Intelligence ai;
    private final TransactionTemplate tx;

    Manuals(JdbcTemplate db, Intelligence ai, TransactionTemplate tx) {
        this.db = db;
        this.ai = ai;
        this.tx = tx;
    }

    static List<Policy> split(String source, int page, String text) {
        List<Policy> chunks = new ArrayList<>();
        String heading = "";
        int part = 0;
        for (String section : text.split("(?m)(?=^(?:Section |[0-9]+(?:[.][0-9]+)*[.)]?\\s+))")) {
            String remaining = section.strip();
            if (remaining.isEmpty()) continue;
            var first = remaining.lines().findFirst().orElse("");
            heading = first.substring(0, Math.min(first.length(), 65));
            while (!remaining.isEmpty()) {
                int end = Math.min(900, remaining.length());
                if (end < remaining.length()) {
                    int cut = remaining.lastIndexOf(". ", end - 1);
                    if (cut < 400) cut = remaining.lastIndexOf(' ', end);
                    if (cut > 400) end = cut + 1;
                }
                String ref = "PDF p." + page + " #" + (++part) + " " + heading;
                chunks.add(new Policy(source, ref, remaining.substring(0, end).strip()));
                remaining = remaining.substring(end).stripLeading();
            }
        }
        return chunks;
    }

    Map<String,Object> ingest(String source, byte[] bytes) {
        require(valid(source, 160), "Provide a source name");
        List<Policy> sections = new ArrayList<>();
        List<Integer> ocrPages = new ArrayList<>();
        try (var pdf = Loader.loadPDF(bytes)) {
            require(!pdf.isEncrypted() && pdf.getNumberOfPages() <= 100, "Expected up to 100 unencrypted pages");
            var renderer = new PDFRenderer(pdf);
            renderer.setSubsamplingAllowed(true);
            for (int i=0; i<pdf.getNumberOfPages(); i++) {
                var stripper = new PDFTextStripper();
                stripper.setStartPage(i+1);
                stripper.setEndPage(i+1);
                String page = stripper.getText(pdf).strip();
                if (page.isBlank()) {
                    var box = pdf.getPage(i).getCropBox();
                    float size = Math.max(box.getWidth(), box.getHeight());
                    require(Float.isFinite(size) && size>0, "Invalid page");
                    page = InvoiceReader.ocr(renderer.renderImage(i, Math.min(3f, 2600f/size)));
                    ocrPages.add(i+1);
                }
                sections.addAll(split(source, i+1, page));
                require(sections.size() <= 300, "Split manual into smaller documents");
            }
        } catch (IOException e) {
            throw invalid("Unreadable policy PDF");
        }
        require(!sections.isEmpty(), "No readable policy text");
        // Compute all embeddings first. A failed request leaves the previous manual intact.
        var vectors = sections.stream().map(p -> ai.vector("search_document: " + p.section() + " " + p.body())).toList();
        tx.executeWithoutResult(status -> {
            db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,1))", source);
            db.update("DELETE FROM policies WHERE source=? AND section LIKE 'PDF p.%'", source);
            for (int i=0; i<sections.size(); i++) {
                Policy p = sections.get(i);
                db.update("INSERT INTO policies(id,source,section,body,embedding) VALUES (?,?,?,?,?::vector)",
                        UUID.randomUUID(), source, p.section(), p.body(), vectors.get(i));
            }
        });
        return Map.of("source", source, "chunks", sections.size(), "ocrPages", ocrPages, "sections", sections);
    }
}
