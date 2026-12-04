package cn.knowledgeharness.knowledge.catalog;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

public interface IntakeStore {
    enum Status { STAGING, QUEUED, PROCESSING, REVIEW, CONFIRMING, FILED, FAILED }
    enum Basis { SOURCE_MAPPING, CONTENT }

    record Upload(UUID id, String uploader, String uploadKey, String fingerprint, String title, String filename,
                  long byteSize, String objectKey, SourceMetadata source, String sourceKey, String reviewer) {}
    record Suggestion(String projectKey, Authority authority, SourceRole sourceRole, List<Integer> evidence, Basis basis) {}
    record Decision(String projectKey, Authority authority, SourceRole sourceRole, UUID documentId, String reason) {}
    record Mapping(String sourceKey, String trustedUploader, String projectKey) {}
    record Item(Upload upload, Status status, UUID leaseToken, int attempts, List<SourceBlock> blocks, Suggestion suggestion,
                Decision decision, String decidedBy, OffsetDateTime decidedAt, UUID documentId, UUID versionId,
                String errorCode, OffsetDateTime createdAt) {}

    Item reserve(Upload upload);
    void queued(UUID id);
    Optional<Item> claim();
    void complete(Item lease, List<SourceBlock> blocks, Suggestion suggestion);
    void fail(Item lease, String code, boolean retry);
    Optional<Item> find(String subject, UUID id);
    List<Item> list(String subject, int page);
    void decide(UUID id, String subject, Decision decision);
    void filed(UUID id, String subject, VersionView version);
    Optional<Mapping> mapping(String sourceKey, String trustedUploader);
    void saveMapping(String subject, Mapping mapping);
}
