package cn.knowledgeharness.infrastructure.indexing;

import cn.knowledgeharness.knowledge.indexing.DocumentParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.tika.Tika;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.Heading;
import org.commonmark.node.SourceSpan;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.text.TextContentRenderer;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

final class FileDocumentParser implements DocumentParser {

    private static final int MAX_TEXT_CHARACTERS = 400_000;
    private static final float SCAN_DPI = 180;
    private static final int MAX_SCAN_PAGES = 8;
    private final Tika tika = new Tika();
    private final TesseractOcr ocr;
    private final Parser markdown = Parser.builder().extensions(List.of(TablesExtension.create()))
            .includeSourceSpans(IncludeSourceSpans.BLOCKS).build();
    private final TextContentRenderer markdownText = TextContentRenderer.builder().build();

    FileDocumentParser(TesseractOcr ocr) {
        this.ocr = ocr;
        ZipSecureFile.setMaxEntrySize(32L * 1024 * 1024);
    }

    @Override
    public List<SourceBlock> parse(Path file, Format format) throws IOException {
        String mime = tika.detect(file);
        List<SourceBlock> blocks = switch (format) {
            case PDF -> {
                expect(mime.equals("application/pdf"));
                yield pdf(file);
            }
            case DOCX -> {
                expect(mime.equals("application/zip") || mime.equals(Format.DOCX.mediaType())
                        || mime.equals("application/x-tika-ooxml"));
                yield docx(file);
            }
            case DOC -> {
                expect(mime.equals("application/x-tika-msoffice") || mime.equals("application/x-ole-storage")
                        || mime.equals(Format.DOC.mediaType()));
                yield doc(file);
            }
            case MD -> markdown(file);
            case TXT -> plainText(file);
            case PNG, JPG, JPEG -> {
                expect(mime.equals(format.mediaType()));
                var output = new Blocks();
                for (var block : ocr.image(file)) output.add(block.content(), block.anchor());
                yield output.blocks;
            }
        };
        if (blocks.isEmpty()) {
            throw new IOException("No text extracted.");
        }
        return blocks;
    }

    private List<SourceBlock> pdf(Path file) throws IOException {
        var output = new Blocks();
        try (var document = Loader.loadPDF(file.toFile())) {
            expect(document.getNumberOfPages() <= 300 && !document.isEncrypted());
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            var renderer = new PDFRenderer(document);
            int scans = 0;
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(document);
                if (text.codePoints().anyMatch(Character::isLetterOrDigit)) {
                    output.add(text, new Anchor(page, null, null, null, null, "PDF_TEXT", null, null));
                    continue;
                }
                var physicalPage = document.getPage(page - 1);
                if (!physicalPage.hasContents()) continue;
                var box = physicalPage.getCropBox();
                expect(++scans <= MAX_SCAN_PAGES && TesseractOcr.accepts((int) (box.getWidth() * SCAN_DPI / 72),
                        (int) (box.getHeight() * SCAN_DPI / 72)));
                var image = renderer.renderImageWithDPI(page - 1, SCAN_DPI, ImageType.RGB);
                try {
                    for (var block : ocr.rendered(image, page)) output.add(block.content(), block.anchor());
                } finally {
                    image.flush();
                }
            }
        }
        return output.blocks;
    }

    private static List<SourceBlock> docx(Path file) throws IOException {
        var output = new Blocks();
        try (var stream = Files.newInputStream(file); var document = new XWPFDocument(stream)) {
            String section = null;
            int paragraphNumber = 0;
            for (var element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    paragraphNumber++;
                    String text = paragraph.getText();
                    if (paragraph.getStyle() != null
                            && paragraph.getStyle().toLowerCase(Locale.ROOT).startsWith("heading")) {
                        section = text.strip();
                    }
                    output.add(text, new Anchor(null, section, null, null, paragraphNumber));
                } else if (element instanceof XWPFTable table) {
                    for (var row : table.getRows()) {
                        String rowText = String.join(" | ", row.getTableCells().stream()
                                .map(cell -> cell.getText()).toList());
                        output.add(rowText, new Anchor(null, section, null, null, null));
                    }
                }
            }
        }
        return output.blocks;
    }

    private static List<SourceBlock> doc(Path file) throws IOException {
        var output = new Blocks();
        try (var stream = Files.newInputStream(file); var document = new HWPFDocument(stream)) {
            var range = document.getRange();
            for (int i = 0; i < range.numParagraphs(); i++) {
                String text = range.getParagraph(i).text().replace('\u0007', ' ');
                output.add(text, new Anchor(null, null, null, null, i + 1));
            }
        }
        return output.blocks;
    }

    private List<SourceBlock> markdown(Path file) throws IOException {
        expect(Files.size(file) <= MAX_TEXT_CHARACTERS * 4L);
        String input = Files.readString(file, StandardCharsets.UTF_8);
        if (input.startsWith("\uFEFF")) input = input.substring(1);
        expect(input.indexOf('\0') < 0);
        var lines = input.lines().toList();
        var sections = new String[6];
        var output = new Blocks();
        for (var node = markdown.parse(input).getFirstChild(); node != null; node = node.getNext()) {
            if (node instanceof Heading heading) {
                int level = heading.getLevel() - 1;
                java.util.Arrays.fill(sections, level, sections.length, null);
                sections[level] = markdownText.render(heading).strip();
            }
            var spans = node.getSourceSpans();
            if (spans.isEmpty()) continue;
            int start = spans.getFirst().getLineIndex();
            int end = spans.stream().mapToInt(SourceSpan::getLineIndex).max().orElse(start);
            var headings = java.util.Arrays.stream(sections).filter(java.util.Objects::nonNull).toList();
            String section = headings.isEmpty() ? null : String.join(" / ", headings);
            output.add(String.join("\n", lines.subList(start, end + 1)),
                    new Anchor(null, section, start + 1, end + 1, null, "MARKDOWN", null, null));
        }
        return output.blocks;
    }

    private static List<SourceBlock> plainText(Path file) throws IOException {
        expect(Files.size(file) <= MAX_TEXT_CHARACTERS * 4L);
        var output = new Blocks();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            var paragraph = new StringBuilder();
            int start = 1;
            int lineNo = 0;
            for (String line; (line = reader.readLine()) != null;) {
                lineNo++;
                if (lineNo == 1 && line.startsWith("\uFEFF")) {
                    line = line.substring(1);
                }
                expect(line.indexOf('\0') < 0);
                if (line.isBlank() || paragraph.length() + line.length() > 840) {
                    output.add(paragraph.toString(), new Anchor(null, null, start, lineNo - 1, null));
                    paragraph.setLength(0);
                }
                if (!line.isBlank()) {
                    if (paragraph.isEmpty()) {
                        start = lineNo;
                    } else {
                        paragraph.append('\n');
                    }
                    paragraph.append(line);
                }
            }
            output.add(paragraph.toString(), new Anchor(null, null, start, lineNo, null));
        }
        return output.blocks;
    }

    private static void expect(boolean accepted) throws IOException {
        if (!accepted) {
            throw new IOException("Document format or size is not supported.");
        }
    }

    private static final class Blocks {
        private final List<SourceBlock> blocks = new ArrayList<>();
        private int characters;

        void add(String input, Anchor anchor) throws IOException {
            String text = input.replace("\u0000", "").strip();
            if (text.isBlank()) {
                return;
            }
            characters += text.length();
            expect(characters <= MAX_TEXT_CHARACTERS && blocks.size() < 512);
            blocks.add(new SourceBlock(text, anchor));
        }
    }
}
