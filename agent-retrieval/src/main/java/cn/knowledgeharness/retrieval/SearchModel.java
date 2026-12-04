package cn.knowledgeharness.retrieval;

import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.Anchor;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SourceMetadata;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class SearchModel {

    private SearchModel() {
    }

    public enum Mode {
        KEYWORD, VECTOR, HYBRID
    }

    public record Evidence(UUID evidenceId, UUID documentId, UUID versionId, int versionNo,
                           UUID spaceId, String scope, String projectKey, String title, String originalFilename,
                           String content, Anchor anchor, String authority, String status,
                           OffsetDateTime effectiveFrom, OffsetDateTime effectiveTo, String source, String sourceNote,
                           SourceMetadata metadata) {
    }

    public record Snapshot(long revision, OffsetDateTime asOf) {
    }

    public record SearchHit(Evidence evidence, double score) {
    }

    public record SearchResult(long revision, OffsetDateTime asOf, Mode mode, String embeddingModel,
                               List<SearchHit> hits) {
    }

    public record RuleResult(long revision, OffsetDateTime asOf, UUID ruleVersionId, String ruleKey,
                             BigDecimal amount, String unit, OffsetDateTime effectiveFrom,
                             OffsetDateTime effectiveTo, boolean globalFallback, Evidence evidence) {
    }

    public record RuleObservation(BigDecimal amount, String unit, Evidence evidence) {
    }

    public record RuleOption(String ruleKey, String title, String excerpt) {}
}
