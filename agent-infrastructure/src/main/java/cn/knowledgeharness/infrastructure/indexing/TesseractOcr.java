package cn.knowledgeharness.infrastructure.indexing;

import cn.knowledgeharness.knowledge.indexing.DocumentParser.TemporaryFailure;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

final class TesseractOcr {

    private static final long MAX_PIXELS = 20_000_000;
    private static final double LINE_RETRY_CONFIDENCE = 78;
    private static final int MAX_LINE_RETRIES = 6;
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private final String command;
    private final String languages;

    TesseractOcr(String command, String languages) {
        this.command = command;
        this.languages = languages;
    }

    static boolean accepts(int width, int height) {
        return width > 0 && height > 0 && (long) width * height <= MAX_PIXELS;
    }

    List<SourceBlock> image(Path file) throws IOException {
        try (var input = ImageIO.createImageInputStream(file.toFile())) {
            if (input == null) throw new IOException("Unreadable image.");
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Unreadable image.");
            var reader = readers.next();
            try {
                reader.setInput(input);
                return extract(file, null, reader.getWidth(0), reader.getHeight(0));
            } finally {
                reader.dispose();
            }
        }
    }

    List<SourceBlock> rendered(BufferedImage image, int page) throws IOException {
        Path file = Files.createTempFile("harness-ocr-page-", ".png");
        try {
            ImageIO.write(image, "PNG", file.toFile());
            return extract(file, page, image.getWidth(), image.getHeight());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private List<SourceBlock> extract(Path file, Integer page, int width, int height) throws IOException {
        if (!accepts(width, height)) throw new IOException("Image exceeds the pixel limit.");
        var paragraphs = recognize(file, width, height, "3");
        var replacements = new IdentityHashMap<Line, Line>();
        if (page == null) {
            var candidates = paragraphs.stream().flatMap(List::stream)
                    .filter(line -> line.words >= 2 && line.confidence() < LINE_RETRY_CONFIDENCE)
                    .sorted(Comparator.comparingDouble(Line::confidence)).limit(MAX_LINE_RETRIES).toList();
            if (!candidates.isEmpty()) {
                var original = ImageIO.read(file.toFile());
                if (original != null) {
                    for (var line : candidates) {
                        Line improved = retryLine(original, line);
                        if (improved != null) replacements.put(line, improved);
                    }
                }
            }
        }
        var blocks = new ArrayList<SourceBlock>();
        for (var paragraph : paragraphs) {
            int left = paragraph.stream().mapToInt(line -> line.x).min().orElseThrow();
            int top = paragraph.stream().mapToInt(line -> line.y).min().orElseThrow();
            int right = paragraph.stream().mapToInt(line -> line.right).max().orElseThrow();
            int bottom = paragraph.stream().mapToInt(line -> line.bottom).max().orElseThrow();
            var lines = paragraph.stream().map(line -> replacements.getOrDefault(line, line)).toList();
            String text = String.join("\n", lines.stream().map(line -> line.text.toString()).toList());
            double confidence = lines.stream().mapToDouble(line -> line.confidence).sum()
                    / lines.stream().mapToInt(line -> line.words).sum();
            blocks.add(new SourceBlock(text, new Anchor(page, null, null, null, null, "OCR", confidence,
                    new Region(left, top, right - left, bottom - top, width, height))));
        }
        return blocks;
    }

    private Line retryLine(BufferedImage original, Line line) throws IOException {
        int padding = Math.max(6, (line.bottom - line.y) / 4);
        int left = Math.max(0, line.x - padding), right = Math.min(original.getWidth(), line.right + padding);
        int verticalPadding = Math.max(4, line.anchorHeight / 4);
        int top = Math.max(0, line.anchorTop - verticalPadding);
        int bottom = Math.min(original.getHeight(), line.anchorTop + line.anchorHeight + verticalPadding);
        int width = (right - left) * 2, height = (bottom - top) * 2;
        if (!accepts(width, height)) return null;
        var crop = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        var graphics = crop.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(original, 0, 0, width, height, left, top, right, bottom, null);
        } finally {
            graphics.dispose();
        }
        stretchContrast(crop);
        Path file = Files.createTempFile("harness-ocr-line-", ".png");
        try {
            ImageIO.write(crop, "PNG", file.toFile());
            var results = recognize(file, width, height, "7").stream().flatMap(List::stream).toList();
            if (results.size() != 1) return null;
            var candidate = results.getFirst();
            return candidate.confidence() > line.confidence() + 2
                    && digits(candidate).equals(digits(line)) ? candidate : null;
        } catch (TemporaryFailure unavailable) {
            return null;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static List<String> digits(Line line) {
        return DIGITS.matcher(line.text).results().map(MatchResult::group).toList();
    }

    private static void stretchContrast(BufferedImage image) {
        byte[] values = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
        int min = 255, max = 0;
        for (byte raw : values) {
            int value = Byte.toUnsignedInt(raw);
            min = Math.min(min, value);
            max = Math.max(max, value);
        }
        if (max == min) return;
        for (int i = 0; i < values.length; i++) {
            values[i] = (byte) ((Byte.toUnsignedInt(values[i]) - min) * 255 / (max - min));
        }
    }

    private List<List<Line>> recognize(Path file, int width, int height, String pageMode) throws IOException {
        Path output = Files.createTempFile("harness-ocr-", ".tsv");
        Process process = null;
        try {
            try {
                process = new ProcessBuilder(command, file.toAbsolutePath().toString(), "stdout", "-l", languages,
                        "--psm", pageMode, "tsv")
                        .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            } catch (IOException unavailable) {
                throw new TemporaryFailure("OCR_UNAVAILABLE", unavailable);
            }
            try {
                if (!process.waitFor(12, TimeUnit.SECONDS)) throw new TemporaryFailure("OCR_TIMEOUT", null);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new TemporaryFailure("OCR_INTERRUPTED", interrupted);
            }
            if (process.exitValue() != 0) throw new TemporaryFailure("OCR_FAILED", null);
            if (Files.size(output) > 8 * 1024 * 1024) throw new IOException("OCR output exceeds the size limit.");
            return lines(output, width, height);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(output);
        }
    }

    private static List<List<Line>> lines(Path output, int width, int height) throws IOException {
        var paragraphs = new LinkedHashMap<String, LinkedHashMap<String, Line>>();
        try (var reader = Files.newBufferedReader(output, StandardCharsets.UTF_8)) {
            reader.readLine();
            for (String row; (row = reader.readLine()) != null;) {
                var cells = row.split("\t", 12);
                if (cells.length != 12 || !"5".equals(cells[0]) || cells[11].isBlank()) continue;
                try {
                    int x = Integer.parseInt(cells[6]), y = Integer.parseInt(cells[7]);
                    int w = Integer.parseInt(cells[8]), h = Integer.parseInt(cells[9]);
                    double confidence = Double.parseDouble(cells[10]);
                    if (x < 0 || y < 0 || w < 1 || h < 1 || x + (long) w > width || y + (long) h > height
                            || !Double.isFinite(confidence) || confidence < 0 || confidence > 100) continue;
                    paragraphs.computeIfAbsent(cells[2] + ":" + cells[3], ignored -> new LinkedHashMap<>())
                            .computeIfAbsent(cells[4], ignored -> new Line()).add(cells[11].strip(), x, y, w, h, confidence);
                } catch (NumberFormatException malformed) {
                    throw new IOException("Invalid OCR coordinates.", malformed);
                }
            }
        }
        return paragraphs.values().stream().map(paragraph -> List.copyOf(paragraph.values())).toList();
    }

    private static final class Line {
        private final StringBuilder text = new StringBuilder();
        private int x = Integer.MAX_VALUE, y = Integer.MAX_VALUE, right, bottom, words;
        private double confidence;
        private double bestWordScore = -1;
        private int anchorTop, anchorHeight;

        double confidence() {
            return confidence / words;
        }

        void add(String value, int left, int top, int width, int height, double score) {
            if (!text.isEmpty()) text.append(' ');
            text.append(value);
            x = Math.min(x, left);
            y = Math.min(y, top);
            right = Math.max(right, left + width);
            bottom = Math.max(bottom, top + height);
            confidence += score;
            words++;
            if (score > bestWordScore) {
                bestWordScore = score;
                anchorTop = top;
                anchorHeight = height;
            }
        }
    }
}
