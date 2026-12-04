package cn.knowledgeharness.evaluation;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RegressionStore {

    record CaseInput(UUID documentId, UUID sourceVersionId, String caseKey, String question, String ruleKey,
                     String expectedStatus, BigDecimal expectedAmount, String expectedUnit, List<String> requiredClaims) {
        public CaseInput {
            requiredClaims = requiredClaims == null ? List.of() : List.copyOf(requiredClaims);
        }
    }

    record CaseView(UUID id, CaseInput definition) { }

    record Job(UUID id, UUID lease, String subject, String projectKey, long snapshotRevision, OffsetDateTime asOf,
               CaseInput definition, UUID expectedVersionId, boolean expectAbsent) { }

    record Observation(String status, List<UUID> citedVersionIds, BigDecimal amount, String unit,
                       String chatModel, String embeddingModel, List<Integer> missingClaims) { }

    record Result(Observation actual, List<String> failedChecks, String error) { }

    record Run(UUID id, long publicationRevision, String caseKey, String phase, long snapshotRevision, OffsetDateTime asOf,
               OffsetDateTime dueAt, String status, int attempts, UUID expectedVersionId, Result result) { }

    CaseView register(String subject, CaseInput input);

    List<Run> runs(String subject, String projectKey, Long publicationRevision);

    Optional<Job> claim();

    void finish(Job job, Result result);

    void retry(Job job, String error);
}
