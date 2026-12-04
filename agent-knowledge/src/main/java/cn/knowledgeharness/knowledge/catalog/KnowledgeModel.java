package cn.knowledgeharness.knowledge.catalog;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.UNSUPPORTED_FORMAT;

public final class KnowledgeModel {

    private KnowledgeModel() {
    }

    public enum Authority {
        OFFICIAL_POLICY, APPROVED_REFERENCE, MEETING_NOTE, CHAT_LOG
    }

    public enum SourceRole { REFERENCE, PLAN, PROPOSAL, OBSERVATION, RELEASE }

    public record SourceMetadata(String url, String locator, SourceRole role) {
    }

    public enum ProjectRole {
        VIEWER, EDITOR, OWNER
    }

    public record RoutingHints(List<String> aliases, List<String> identifierPrefixes, List<String> identifiers) {
        public static final RoutingHints EMPTY = new RoutingHints(List.of(), List.of(), List.of());

        public RoutingHints {
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
            identifierPrefixes = identifierPrefixes == null ? List.of() : List.copyOf(identifierPrefixes);
            identifiers = identifiers == null ? List.of() : List.copyOf(identifiers);
        }
    }

    public record SpaceView(UUID spaceId, String scope, String projectKey, String displayName,
                            boolean canEdit, boolean canPublish, RoutingHints routing) {
        public SpaceView(UUID spaceId, String scope, String projectKey, String displayName,
                         boolean canEdit, boolean canPublish) {
            this(spaceId, scope, projectKey, displayName, canEdit, canPublish, RoutingHints.EMPTY);
        }
    }

    public record MemberView(String subject, String displayName, ProjectRole role, boolean enabled) {
    }

    public record DocumentPage(List<VersionView> items, int page, int size, boolean hasMore) {
    }

    public enum Format {
        PDF("application/pdf"),
        DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        DOC("application/msword"),
        MD("text/markdown"),
        TXT("text/plain"),
        PNG("image/png"), JPG("image/jpeg"), JPEG("image/jpeg");

        private final String mediaType;

        Format(String mediaType) {
            this.mediaType = mediaType;
        }

        public String mediaType() {
            return mediaType;
        }

        public static Format fromFilename(String filename) {
            int dot = filename.lastIndexOf('.');
            if (dot >= 0) {
                String extension = filename.substring(dot + 1).toUpperCase(Locale.ROOT);
                for (Format candidate : values()) {
                    if (candidate.name().equals(extension)) {
                        return candidate;
                    }
                }
            }
            throw new KnowledgeException(UNSUPPORTED_FORMAT, "Supported formats are PDF, DOCX, DOC, MD, TXT, PNG and JPEG.");
        }
    }

    public record Region(int x, int y, int width, int height, int imageWidth, int imageHeight) {
    }

    public record Anchor(Integer pageNumber, String section, Integer lineStart,
                         Integer lineEnd, Integer paragraphNumber, String extraction, Double confidence, Region region) {
        public Anchor(Integer pageNumber, String section, Integer lineStart, Integer lineEnd, Integer paragraphNumber) {
            this(pageNumber, section, lineStart, lineEnd, paragraphNumber, null, null, null);
        }
    }

    public record SourceBlock(String content, Anchor anchor) {
    }

    public record IndexedChunk(UUID id, int ordinal, String content, Anchor anchor,
                               String searchTerms, float[] embedding) {
    }

    public enum RuleEvidenceRole { PROPOSED, OBSERVED }

    public record RuleInput(String ruleKey, BigDecimal amount, String unit, UUID sourceChunkId,
                            boolean allowGlobalFallback, RuleEvidenceRole evidenceRole) {
        public RuleInput {
            evidenceRole = evidenceRole == null ? RuleEvidenceRole.PROPOSED : evidenceRole;
        }

        public RuleInput(String ruleKey, BigDecimal amount, String unit, UUID sourceChunkId, boolean allowGlobalFallback) {
            this(ruleKey, amount, unit, sourceChunkId, allowGlobalFallback, RuleEvidenceRole.PROPOSED);
        }
    }

    public record RuleCandidate(UUID ruleVersionId, String ruleKey, BigDecimal amount, String unit,
                                UUID sourceChunkId, String reviewStatus, RuleEvidenceRole evidenceRole) {
    }

    public record VersionView(UUID documentId, UUID versionId, UUID spaceId, String projectKey,
                              int versionNo, UUID previousVersionId, String title, String originalFilename,
                              String mediaType, long byteSize, String sha256, Authority authority,
                              String ingestStatus, String reviewStatus, String knowledgeStatus,
                              int chunkCount, int attemptCount, String errorCode,
                              OffsetDateTime createdAt, OffsetDateTime updatedAt, SourceMetadata sourceMetadata) {
    }

    public record ChunkView(UUID chunkId, int ordinal, String content, Anchor anchor, String embeddingModel) {
    }

    public record VersionEvent(long seq, String eventType, String detailCode, OffsetDateTime at) {
    }

    public record VersionDetails(VersionView version, List<RuleCandidate> ruleCandidates,
                                 List<VersionEvent> events) {
    }

    public record UploadReservation(VersionView version, String objectKey) {
    }

    public record UploadCommand(UUID documentId, String projectKey, String title, String filename,
                                Format format, Authority authority, long byteSize, String sha256,
                                String idempotencyKey, String fingerprint, SourceMetadata sourceMetadata, List<SourceBlock> prepared) {
    }

    public record IngestJob(UUID versionId, UUID spaceId, String originalFilename, String objectKey,
                            UUID leaseToken, int attemptCount, List<SourceBlock> prepared) {
    }

    public record StoredFile(String objectKey, String filename, String mediaType, long byteSize) {
    }

    public record PublicationCommand(long expectedRevision, OffsetDateTime effectiveFrom,
                                     OffsetDateTime effectiveTo, List<UUID> ruleVersionIds, boolean archive,
                                     List<UUID> feedbackIds) {
        public PublicationCommand {
            ruleVersionIds = ruleVersionIds == null ? List.of() : List.copyOf(ruleVersionIds);
            feedbackIds = feedbackIds == null ? List.of() : List.copyOf(feedbackIds);
        }

        public PublicationCommand(long expectedRevision, OffsetDateTime effectiveFrom, OffsetDateTime effectiveTo,
                                  List<UUID> ruleVersionIds, boolean archive) {
            this(expectedRevision, effectiveFrom, effectiveTo, ruleVersionIds, archive, List.of());
        }
    }

    public record PublicationView(long revision, UUID versionId, OffsetDateTime effectiveFrom,
                                  OffsetDateTime effectiveTo, String operation) {
    }
}
