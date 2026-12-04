package cn.knowledgeharness.runtime;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static cn.knowledgeharness.runtime.AgentModel.*;

public interface AgentCheckpoints {

    record Checkpoint(String ruleKey, OffsetDateTime requestedTime, List<String> replies, boolean scopeNeeded,
                      boolean reviewerAsked, String reviewPrompt, List<UUID> disputed, UUID officialEvidenceId,
                      Decision decision, UUID selectedEvidenceId) {
    }

    record SavedTask(UUID taskId, String subject, String question, String project, String status, long version,
                     Long revision, Checkpoint checkpoint, FollowUp followUp, Answer answer,
                     OffsetDateTime asOf, boolean scopeExplicit) {
    }

    record FollowUpDraft(UUID id, String kind, String prompt) {
    }

    SavedTask load(UUID taskId, String actor, boolean review);

    Optional<SavedTask> claimExpired();

    void save(UUID taskId, long expectedVersion, Checkpoint checkpoint, Answer answer, FollowUpDraft followUp);

    boolean replayed(UUID taskId, String actor, String requestKey, String fingerprint);

    /** Returns false for a previously applied identical request. */
    boolean resume(SavedTask task, String actor, boolean reviewer, long expectedVersion, String requestKey,
                   String fingerprint, String project, Checkpoint checkpoint, String action, String reason,
                   Publication publication);

    List<TaskView> inbox(String subject);

    List<TaskSummary> history(String subject);
}
