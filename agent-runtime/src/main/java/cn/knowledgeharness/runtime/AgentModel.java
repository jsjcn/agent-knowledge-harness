package cn.knowledgeharness.runtime;

import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.Anchor;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.RoutingHints;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class AgentModel {

    private AgentModel() {
    }

    public enum Status {
        ANSWERED, PARTIAL, INSUFFICIENT, CONFLICT, WAITING_CLARIFICATION, WAITING_CONFIRMATION, UNAVAILABLE, GUIDANCE
    }

    public record Question(String question, String projectKey, OffsetDateTime asOf, String ruleKey,
                           UUID conversationId, Long expectedTurn) {
        public Question(String question, String projectKey, OffsetDateTime asOf, String ruleKey) {
            this(question, projectKey, asOf, ruleKey, null, null);
        }
    }

    public record ProjectOption(String projectKey, String displayName, RoutingHints routing) {
        public ProjectOption(String projectKey, String displayName) {
            this(projectKey, displayName, RoutingHints.EMPTY);
        }

        public ProjectOption {
            if (routing == null) routing = RoutingHints.EMPTY;
        }
    }

    public record Citation(UUID evidenceId, UUID documentId, UUID versionId, int versionNo, String title,
                           String scope, String projectKey, Anchor anchor, String fileUrl, String originalUrl,
                           String sourceNote, String excerpt) {
    }

    public record Claim(String text, UUID evidenceId, List<UUID> evidenceIds) {
        public Claim {
            evidenceIds = evidenceIds == null ? evidenceId == null ? List.of() : List.of(evidenceId) : List.copyOf(evidenceIds);
        }

        public Claim(String text, UUID evidenceId) {
            this(text, evidenceId, null);
        }
    }

    public record RuleFact(String key, UUID ruleVersionId, BigDecimal amount, String unit) {
    }

    public record Answer(UUID taskId, Status status, String projectKey, List<ProjectOption> options,
                         OffsetDateTime asOf, Long publicationRevision, String chatModel, String embeddingModel,
                         String answer, List<Claim> claims, List<Citation> citations, String eventsUrl,
                         long stateVersion, UUID followUpId, RuleFact ruleFact, List<String> projectKeys) {
        public Answer {
            projectKeys = projectKeys == null ? List.of() : List.copyOf(projectKeys);
        }

        public Answer(UUID taskId, Status status, String projectKey, List<ProjectOption> options,
                      OffsetDateTime asOf, Long publicationRevision, String chatModel, String embeddingModel,
                      String answer, List<Claim> claims, List<Citation> citations, String eventsUrl,
                      long stateVersion, UUID followUpId, RuleFact ruleFact) {
            this(taskId, status, projectKey, options, asOf, publicationRevision, chatModel, embeddingModel,
                    answer, claims, citations, eventsUrl, stateVersion, followUpId, ruleFact, List.of());
        }
    }

    public record Event(long sequence, String node, String outcome, long elapsedMs, OffsetDateTime occurredAt) {
    }

    public enum Decision { CONFIRM, REJECT, REQUEST_MORE_INFO }

    public record Clarification(long expectedVersion, String reply, String projectKey) {
    }

    public record Review(long expectedVersion, Decision decision, String reason, UUID evidenceId, Publication publication) {
    }

    public record Publication(UUID documentId, UUID versionId, UUID ruleVersionId, Long expectedRevision,
                              OffsetDateTime effectiveFrom, OffsetDateTime effectiveTo) {
    }

    public record FollowUp(UUID id, String kind, String status, String projectKey, String assignee, String prompt,
                           OffsetDateTime createdAt, OffsetDateTime expiresAt) {
    }

    public record TaskView(UUID taskId, String status, long stateVersion, String originalQuestion, String projectKey,
                           Long publicationRevision, FollowUp followUp, Answer answer) {
    }

    public record TaskSummary(UUID taskId, String status, String originalQuestion, String projectKey, OffsetDateTime createdAt,
                              UUID conversationId) {
    }
}
