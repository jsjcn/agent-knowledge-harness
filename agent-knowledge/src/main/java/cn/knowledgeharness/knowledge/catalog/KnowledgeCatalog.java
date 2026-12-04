package cn.knowledgeharness.knowledge.catalog;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

public interface KnowledgeCatalog {

    UploadReservation reserveUpload(String subject, UploadCommand command);

    void uploadStored(UUID versionId);

    void uploadFailed(UUID versionId);

    Optional<IngestJob> claimIngestJob();

    boolean finishIngestJob(IngestJob job, String embeddingModel, List<IndexedChunk> chunks, List<RuleInput> rules);

    void failIngestJob(IngestJob job, String code, boolean retryable);

    VersionDetails version(String subject, UUID documentId, UUID versionId);

    List<VersionView> versions(String subject, UUID documentId);

    DocumentPage documents(String subject, String projectKey, String title, int page, int size);

    List<ChunkView> chunks(String subject, UUID documentId, UUID versionId);

    StoredFile file(String subject, UUID documentId, UUID versionId);

    VersionView submit(String subject, UUID documentId, UUID versionId);

    VersionView reject(String subject, UUID documentId, UUID versionId);

    RuleCandidate proposeRule(String subject, UUID documentId, UUID versionId, RuleInput rule);

    PublicationView publish(String subject, UUID documentId, UUID versionId, PublicationCommand command);

    long currentRevision(String subject);

    List<SpaceView> visibleSpaces(String subject);

    SpaceView createProject(String subject, String projectKey, String displayName);

    SpaceView renameProject(String subject, String projectKey, String displayName);
    SpaceView configureRouting(String subject, String projectKey, RoutingHints routing);

    List<MemberView> members(String subject, String projectKey);

    MemberView putMember(String subject, String projectKey, String member, ProjectRole role, boolean enabled);
}
