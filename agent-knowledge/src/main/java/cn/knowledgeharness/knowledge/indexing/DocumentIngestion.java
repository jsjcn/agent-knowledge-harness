package cn.knowledgeharness.knowledge.indexing;

import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.storage.DocumentObjectStore;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

public final class DocumentIngestion {

    private static final int CHUNK_SIZE = 800;
    private static final int CHUNK_OVERLAP = 80;
    private static final int MAX_CHUNKS = 512;
    private static final int EMBEDDING_BATCH = 32;
    public record RulePattern(String ruleKey, String unit, Pattern expression) {
    }

    private final KnowledgeCatalog catalog;
    private final DocumentObjectStore objects;
    private final DocumentParser parser;
    private final SearchTerms terms;
    private final EmbeddingPort embeddings;
    private final List<RulePattern> rulePatterns;

    public DocumentIngestion(KnowledgeCatalog catalog, DocumentObjectStore objects, DocumentParser parser,
                             SearchTerms terms, EmbeddingPort embeddings, List<RulePattern> rulePatterns) {
        this.catalog = catalog;
        this.objects = objects;
        this.parser = parser;
        this.terms = terms;
        this.embeddings = embeddings;
        this.rulePatterns = List.copyOf(rulePatterns);
    }

    public void runNext() {
        catalog.claimIngestJob().ifPresent(this::process);
    }

    private void process(IngestJob job) {
        try {
            List<SourceBlock> blocks = job.prepared() == null
                    ? DocumentPreprocessing.parseStored(objects, parser, job.objectKey(), job.originalFilename()) : job.prepared();
            if (blocks.isEmpty()) {
                catalog.failIngestJob(job, "INVALID_DOCUMENT", false);
                return;
            }
            List<SourceBlock> chunks = split(blocks);
            if (chunks.size() > MAX_CHUNKS || chunks.isEmpty()) {
                catalog.failIngestJob(job, "DOCUMENT_TOO_COMPLEX", false);
                return;
            }
            List<IndexedChunk> indexed = index(chunks);
            catalog.finishIngestJob(job, embeddings.modelKey(), indexed, extractRules(indexed));
        } catch (DocumentParser.TemporaryFailure failure) {
            catalog.failIngestJob(job, failure.code(), true);
        } catch (IOException | RuntimeException exception) {
            catalog.failIngestJob(job, "INGESTION_TEMPORARILY_FAILED", true);
        }
    }

    private static List<SourceBlock> split(List<SourceBlock> blocks) {
        var result = new ArrayList<SourceBlock>();
        for (SourceBlock block : blocks) {
            int[] chars = block.content().codePoints().toArray();
            int start = 0;
            while (start < chars.length) {
                int end = Math.min(start + CHUNK_SIZE, chars.length);
                if (end < chars.length) {
                    for (int position = end; position > end - 120; position--) {
                        if (Character.isWhitespace(chars[position - 1])) {
                            end = position;
                            break;
                        }
                    }
                }
                String text = new String(chars, start, end - start).strip();
                if (!text.isBlank()) {
                    result.add(new SourceBlock(text, block.anchor()));
                }
                if (end == chars.length || result.size() > MAX_CHUNKS) {
                    break;
                }
                start = end - CHUNK_OVERLAP;
            }
            if (result.size() > MAX_CHUNKS) {
                break;
            }
        }
        return result;
    }

    private List<IndexedChunk> index(List<SourceBlock> chunks) {
        var indexed = new ArrayList<IndexedChunk>();
        for (int from = 0; from < chunks.size(); from += EMBEDDING_BATCH) {
            var batch = chunks.subList(from, Math.min(from + EMBEDDING_BATCH, chunks.size()));
            List<float[]> vectors = embeddings.embed(batch.stream().map(SourceBlock::content).toList());
            if (vectors.size() != batch.size()) {
                throw new IllegalStateException("Embedding response count did not match the input.");
            }
            for (int i = 0; i < batch.size(); i++) {
                SourceBlock block = batch.get(i);
                indexed.add(new IndexedChunk(UUID.randomUUID(), from + i + 1, block.content(), block.anchor(),
                        String.join(" ", terms.tokenize(block.content())), vectors.get(i)));
            }
        }
        return indexed;
    }

    private List<RuleInput> extractRules(List<IndexedChunk> chunks) {
        var rules = new ArrayList<RuleInput>();
        for (var rule : rulePatterns) {
            for (var chunk : chunks) {
                var matches = rule.expression().matcher(chunk.content());
                while (matches.find()) {
                    rules.add(new RuleInput(rule.ruleKey(), new BigDecimal(matches.group(1)), rule.unit(), chunk.id(), false));
                }
            }
        }
        return rules;
    }
}
