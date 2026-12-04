package cn.knowledgeharness.task;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface KnowledgeFeedback {

    enum Category { CORRECT, INCOMPLETE, WRONG_PROJECT, WRONG_CITATION, STALE_KNOWLEDGE, OTHER }

    record Submission(long answerVersion, Category category, UUID evidenceId, String comment) { }

    record Entry(UUID id, UUID taskId, long answerVersion, String projectKey, String originalQuestion,
                 Category category, UUID evidenceId, String comment, Long resolvedRevision, OffsetDateTime createdAt) { }

    Entry submit(String subject, UUID taskId, String requestKey, Submission submission);

    List<Entry> list(String subject, String projectKey);
}
