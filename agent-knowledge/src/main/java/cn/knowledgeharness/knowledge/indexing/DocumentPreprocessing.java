package cn.knowledgeharness.knowledge.indexing;

import cn.knowledgeharness.knowledge.storage.DocumentObjectStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

public final class DocumentPreprocessing {
    private DocumentPreprocessing() {}

    public static List<SourceBlock> parseStored(DocumentObjectStore objects, DocumentParser parser,
                                                String objectKey, String filename) throws IOException {
        var temp = Files.createTempFile("harness-ingest-", ".tmp");
        try {
            try (var stream = objects.open(objectKey).orElseThrow(() -> new IOException("Object is unavailable."))) {
                Files.copy(stream, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                return parser.parse(temp, Format.fromFilename(filename));
            } catch (DocumentParser.TemporaryFailure failure) {
                throw failure;
            } catch (IOException | RuntimeException invalidDocument) {
                return List.of();
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
