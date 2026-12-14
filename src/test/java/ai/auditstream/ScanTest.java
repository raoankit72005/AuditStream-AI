package ai.auditstream;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ScanTest {
    static byte[] picture(String format) throws Exception {
        try (var pdf = Loader.loadPDF(Path.of("demo/invoice.pdf").toFile())) {
            var out = new ByteArrayOutputStream();
            ImageIO.write(new PDFRenderer(pdf).renderImage(0, 2), format, out);
            return out.toByteArray();
        }
    }

    @Test void printedImagesAndScannedPdf() throws Exception {
        for (String format : new String[]{"png","jpg"}) {
            var result = InvoiceReader.read(picture(format), false);
            assertTrue(result.review());
            assertTrue(result.text().contains("120000"), result.text());
        }
        try (var pdf = new PDDocument()) {
            var page = new PDPage();
            pdf.addPage(page);
            try (var content = new PDPageContentStream(pdf, page)) {
                content.drawImage(JPEGFactory.createFromByteArray(pdf, picture("jpg")), 0, 0, 612, 792);
            }
            var bytes = new ByteArrayOutputStream();
            pdf.save(bytes);
            var scan = InvoiceReader.read(bytes.toByteArray(), false);
            assertTrue(scan.review());
            assertTrue(scan.text().contains("120000"), scan.text());
            assertEquals(1, InvoiceReader.read(bytes.toByteArray(), true).pages().size());
        }
    }
}
