package ai.auditstream;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.server.ResponseStatusException;
import static ai.auditstream.Contracts.*;
import static org.springframework.http.HttpStatus.*;

final class InvoiceReader {
    record Input(String text, List<Media> pages, boolean review) {}

    static Input read(byte[] bytes, boolean handwritten) {
        var input = new InvoiceReader();
        try {
            if (bytes.length >= 5 && new String(bytes, 0, 5, java.nio.charset.StandardCharsets.US_ASCII).equals("%PDF-")) {
                try (var pdf = Loader.loadPDF(bytes)) {
                    require(!pdf.isEncrypted() && pdf.getNumberOfPages() > 0 && pdf.getNumberOfPages() <= 10,
                            "Expected 1-10 unencrypted pages");
                    var renderer = new PDFRenderer(pdf);
                    renderer.setSubsamplingAllowed(true);
                    for (int i = 0; i < pdf.getNumberOfPages(); i++) {
                        var stripper = new PDFTextStripper();
                        stripper.setStartPage(i+1);
                        stripper.setEndPage(i+1);
                        String layer = handwritten ? "" : stripper.getText(pdf).strip();
                        if (layer.length() >= 40) {
                            input.text.append(layer).append('\n');
                        } else {
                            var box = pdf.getPage(i).getCropBox();
                            float longest = Math.max(box.getWidth(), box.getHeight());
                            require(longest > 0 && Float.isFinite(longest), "Invalid page dimensions");
                            float scale = Math.min(3f, (handwritten ? 1600f : 2800f) / longest);
                            input.page(renderer.renderImage(i, scale), handwritten);
                        }
                    }
                }
            } else {
                input.page(image(bytes), handwritten);
            }
            String result = input.text.toString().strip();
            require(result.length() <= 6000, "Extracted text exceeds 6000 characters");
            return new Input(result, input.pages, input.review);
        } catch (IOException | IllegalArgumentException e) {
            throw invalid("Unreadable PDF, JPEG or PNG");
        }
    }

    private final StringBuilder text = new StringBuilder();
    private final List<Media> pages = new ArrayList<>();
    private boolean review;

    private static BufferedImage image(byte[] bytes) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new ResponseStatusException(UNSUPPORTED_MEDIA_TYPE, "Use PDF, JPEG or PNG");
            var reader = readers.next();
            try {
                String type = reader.getFormatName();
                if (!type.equalsIgnoreCase("JPEG") && !type.equalsIgnoreCase("PNG"))
                    throw new ResponseStatusException(UNSUPPORTED_MEDIA_TYPE, "Use PDF, JPEG or PNG");
                reader.setInput(stream);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                require((long) w*h <= 25000000 && Math.max(w,h) <= 12000, "Image too large");
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    private void page(BufferedImage source, boolean handwriting) throws IOException {
        review = true;
        double scale = Math.min(1, (handwriting ? 1600.0 : 2800.0) / Math.max(source.getWidth(), source.getHeight()));
        int w = Math.max(1, (int)(source.getWidth()*scale));
        int h = Math.max(1, (int)(source.getHeight()*scale));
        var rgb = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = rgb.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(source, 0, 0, w, h, Color.WHITE, null);
        g.dispose();
        if (handwriting) {
            var out = new ByteArrayOutputStream();
            ImageIO.write(rgb, "jpg", out);
            pages.add(new Media(MimeTypeUtils.IMAGE_JPEG, new ByteArrayResource(out.toByteArray())));
        } else {
            text.append(ocr(rgb)).append('\n');
        }
    }

    private static String ocr(BufferedImage page) throws IOException {
        Path dir = Files.createTempDirectory("invoice-");
        Path file = dir.resolve("page.png"), output = dir.resolve("result.txt");
        Process process = null;
        try {
            ImageIO.write(page, "png", file.toFile());
            var builder = new ProcessBuilder("tesseract", file.toString(), dir.resolve("result").toString(),
                    "-l", "eng", "--psm", "6").redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put("OMP_THREAD_LIMIT", "2");
            process = builder.start();
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "OCR failed or timed out");
            return Files.readString(output).strip();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "OCR interrupted");
        } catch (IOException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Check Tesseract and English language data", e);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(file);
            Files.deleteIfExists(output);
            Files.deleteIfExists(dir);
        }
    }
}
