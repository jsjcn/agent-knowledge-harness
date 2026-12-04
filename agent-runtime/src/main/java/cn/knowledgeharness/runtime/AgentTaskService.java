package cn.knowledgeharness.runtime;

import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.retrieval.KnowledgeSearch;
import cn.knowledgeharness.retrieval.SearchModel.Snapshot;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.CONFLICT;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.INVALID_REQUEST;
import static cn.knowledgeharness.runtime.AgentCheckpoints.*;
import static cn.knowledgeharness.runtime.AgentModel.*;

/** Authorizes human inputs and resumes the graph from the committed business checkpoint. */
public final class AgentTaskService {

    private final AgentCheckpoints checkpoints;
    private final AgentWorkflow workflow;
    private final KnowledgeSearch search;
    private final ObjectMapper json;

    public AgentTaskService(AgentCheckpoints checkpoints, AgentWorkflow workflow, KnowledgeSearch search, ObjectMapper json) {
        this.checkpoints = checkpoints;
        this.workflow = workflow;
        this.search = search;
        this.json = json;
    }

    public TaskView task(UUID taskId, String actor, boolean review) {
        return view(checkpoints.load(taskId, actor, review), actor);
    }

    public List<TaskView> inbox(String actor) {
        return checkpoints.inbox(actor);
    }

    public List<TaskSummary> history(String actor) {
        return checkpoints.history(actor);
    }

    public TaskView clarify(UUID taskId, String actor, String key, Clarification input) {
        var task = checkpoints.load(taskId, actor, false);
        var fingerprint = fingerprint(key, input);
        if (checkpoints.replayed(taskId, actor, key, fingerprint)) {
            return view(task, actor);
        }
        requireWaiting(task, input.expectedVersion(), Status.WAITING_CLARIFICATION);
        var before = task.checkpoint();
        var reply = bounded(input.reply(), 400);
        if (reply == null && input.projectKey() == null) {
            throw invalid("Provide a clarification or select a project.");
        }
        if (!before.scopeNeeded() && input.projectKey() != null) {
            throw invalid("The project was already confirmed.");
        }
        String project = input.projectKey() == null ? task.project() : "GLOBAL".equals(input.projectKey())
                ? null : input.projectKey();
        var replies = new ArrayList<>(before.replies());
        if (reply != null) {
            replies.add(reply);
        }
        var next = new Checkpoint(before.ruleKey(), before.requestedTime(), replies,
                before.scopeNeeded() && input.projectKey() == null, false, null, before.disputed(),
                before.officialEvidenceId(), null, null);
        boolean accepted = checkpoints.resume(task, actor, false, input.expectedVersion(), key, fingerprint, project, next,
                "CLARIFIED", null, null);
        return afterInput(taskId, actor, false, accepted);
    }

    public TaskView review(UUID taskId, String actor, String key, Review input) {
        var task = checkpoints.load(taskId, actor, true);
        var fingerprint = fingerprint(key, input);
        if (checkpoints.replayed(taskId, actor, key, fingerprint)) {
            return view(task, actor);
        }
        requireWaiting(task, input.expectedVersion(), Status.WAITING_CONFIRMATION);
        var before = task.checkpoint();
        var reason = bounded(input.reason(), 400);
        if (input.decision() == null || reason == null) {
            throw invalid("A decision and its reason are required.");
        }
        var publication = input.publication();
        var selected = input.evidenceId();
        if (input.decision() == Decision.CONFIRM) {
            if (publication != null) {
                if (before.ruleKey() == null || selected != null || publication.documentId() == null
                        || publication.versionId() == null || publication.ruleVersionId() == null
                        || publication.expectedRevision() == null || publication.expectedRevision() < 0
                        || publication.effectiveFrom() == null) {
                    throw invalid("Provide a complete official rule publication or confirm one cited source.");
                }
            } else if (selected == null || !before.disputed().contains(selected)
                    || (before.ruleKey() != null && !selected.equals(before.officialEvidenceId()))) {
                throw invalid("Confirm a cited source. For a formal rule, select the registered rule or submit an official publication.");
            } else {
                if (search.activeAt(actor, task.project(), new Snapshot(task.revision(), task.asOf()), Set.of(selected)).isEmpty()) {
                    throw new KnowledgeException(CONFLICT, "The selected evidence is no longer applicable.");
                }
            }
        } else if (publication != null || selected != null) {
            throw invalid("Only confirmation can select evidence or publish a rule.");
        }
        boolean requestInfo = input.decision() == Decision.REQUEST_MORE_INFO;
        if (requestInfo && before.replies().size() >= 2) {
            throw new KnowledgeException(CONFLICT, "The clarification limit has been reached; confirm or reject this review.");
        }
        var next = new Checkpoint(before.ruleKey(), before.requestedTime(), before.replies(), false, requestInfo,
                requestInfo ? reason : null, before.disputed(), before.officialEvidenceId(), input.decision(), selected);
        boolean accepted = checkpoints.resume(task, actor, true, input.expectedVersion(), key, fingerprint, task.project(),
                next, input.decision().name(), reason, publication);
        return afterInput(taskId, actor, true, accepted);
    }

    private TaskView afterInput(UUID taskId, String actor, boolean review, boolean accepted) {
        var task = checkpoints.load(taskId, actor, review);
        if (accepted) {
            workflow.resume(task);
            task = checkpoints.load(taskId, actor, review);
        }
        return view(task, actor);
    }

    private TaskView view(SavedTask task, String actor) {
        var answer = task.answer();
        if (answer != null && !answer.citations().isEmpty()) {
            var snapshot = new Snapshot(answer.publicationRevision(), answer.asOf());
            var groups = answer.citations().stream().collect(Collectors.groupingBy(
                    citation -> citation.projectKey() == null ? "GLOBAL" : citation.projectKey(),
                    Collectors.mapping(Citation::evidenceId, Collectors.toSet())));
            if (groups.entrySet().stream().anyMatch(group -> search.activeAt(actor,
                    "GLOBAL".equals(group.getKey()) ? null : group.getKey(), snapshot, group.getValue()).size() != group.getValue().size())) {
                answer = null;
            }
        }
        if (answer != null && task.checkpoint() != null && task.checkpoint().scopeNeeded()) {
            answer = new Answer(answer.taskId(), answer.status(), answer.projectKey(), workflow.projectOptions(actor), answer.asOf(),
                    answer.publicationRevision(), answer.chatModel(), answer.embeddingModel(), answer.answer(), answer.claims(),
                    answer.citations(), answer.eventsUrl(), answer.stateVersion(), answer.followUpId(), answer.ruleFact(), answer.projectKeys());
        }
        return new TaskView(task.taskId(), task.status(), task.version(), task.question(), task.project(), task.revision(),
                task.followUp(), answer);
    }

    private String fingerprint(String key, Object request) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw invalid("Provide a valid Idempotency-Key.");
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(json.writer().without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                            .writeValueAsBytes(request)));
        } catch (NoSuchAlgorithmException | JsonProcessingException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static String bounded(String value, int max) {
        if (value != null && (value.length() > max || value.indexOf('\0') >= 0)) {
            throw invalid("The supplied text is too long or invalid.");
        }
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static void requireWaiting(SavedTask task, long expected, Status status) {
        if (task.checkpoint() == null || task.version() != expected || !status.name().equals(task.status())) {
            throw new KnowledgeException(CONFLICT, "Reload the current task version before submitting input.");
        }
    }

    private static KnowledgeException invalid(String message) {
        return new KnowledgeException(INVALID_REQUEST, message);
    }

}
