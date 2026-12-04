package cn.knowledgeharness.web;

import cn.knowledgeharness.runtime.AgentConversations;
import cn.knowledgeharness.runtime.AgentRunLog;
import cn.knowledgeharness.runtime.AgentTaskService;
import cn.knowledgeharness.runtime.AgentWorkflow;
import cn.knowledgeharness.task.KnowledgeFeedback;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static cn.knowledgeharness.runtime.AgentModel.*;

@RestController
@RequestMapping("/api/agent")
class AgentController {

    private final AgentWorkflow workflow;
    private final AgentTaskService tasks;
    private final AgentRunLog log;
    private final KnowledgeFeedback feedback;
    private final AgentEventStream streams;
    private final AgentConversations conversations;

    AgentController(AgentWorkflow workflow, AgentTaskService tasks, AgentRunLog log, KnowledgeFeedback feedback,
                    AgentEventStream streams, AgentConversations conversations) {
        this.workflow = workflow;
        this.tasks = tasks;
        this.log = log;
        this.feedback = feedback;
        this.streams = streams;
        this.conversations = conversations;
    }

    @PostMapping("/ask")
    Answer ask(Principal actor, @RequestBody AskBody body) {
        return workflow.ask(actor.getName(), body.command());
    }

    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter askLive(Principal actor, @RequestBody AskBody body) {
        return streams.open(actor.getName(), body.command());
    }

    @PostMapping("/conversations")
    AgentConversations.Conversation createConversation(Principal actor) {
        return conversations.create(actor.getName());
    }

    @GetMapping("/conversations")
    List<AgentConversations.Conversation> conversations(Principal actor) {
        return conversations.list(actor.getName());
    }

    @GetMapping("/conversations/{conversationId}")
    AgentConversations.Page conversation(Principal actor, @PathVariable UUID conversationId,
                                         @RequestParam(required = false) Long before) {
        var history = conversations.history(actor.getName(), conversationId, before);
        var turns = history.turns().stream().map(turn -> new AgentConversations.Turn(turn.number(),
                tasks.task(turn.taskId(), actor.getName(), false))).toList();
        return new AgentConversations.Page(history.conversation(), turns, history.before());
    }

    @GetMapping("/tasks")
    List<TaskSummary> history(Principal actor) {
        return tasks.history(actor.getName());
    }

    @GetMapping("/tasks/{taskId}/events")
    List<Event> events(Principal actor, @PathVariable UUID taskId, @RequestParam(defaultValue = "0") long after) {
        return log.events(taskId, actor.getName(), after);
    }

    @GetMapping("/tasks/{taskId}")
    TaskView task(Principal actor, @PathVariable UUID taskId, @RequestParam(defaultValue = "false") boolean review) {
        return tasks.task(taskId, actor.getName(), review);
    }

    @GetMapping("/followups")
    List<TaskView> followups(Principal actor) {
        return tasks.inbox(actor.getName());
    }

    @PostMapping("/tasks/{taskId}/feedback")
    KnowledgeFeedback.Entry feedback(Principal actor, @PathVariable UUID taskId,
                                     @RequestHeader("Idempotency-Key") String key,
                                     @RequestBody KnowledgeFeedback.Submission input) {
        return feedback.submit(actor.getName(), taskId, key, input);
    }

    @GetMapping("/feedback")
    List<KnowledgeFeedback.Entry> feedback(Principal actor, @RequestParam(required = false) String projectKey) {
        return feedback.list(actor.getName(), KnowledgeController.project(projectKey));
    }

    @PostMapping("/tasks/{taskId}/clarify")
    TaskView clarify(Principal actor, @PathVariable UUID taskId, @RequestHeader("Idempotency-Key") String key,
                     @RequestBody Clarification body) {
        return tasks.clarify(taskId, actor.getName(), key, new Clarification(body.expectedVersion(), body.reply(),
                KnowledgeController.project(body.projectKey())));
    }

    @PostMapping("/tasks/{taskId}/decision")
    TaskView decision(Principal actor, @PathVariable UUID taskId, @RequestHeader("Idempotency-Key") String key,
                      @RequestBody DecisionBody body) {
        return tasks.review(taskId, actor.getName(), key, new Review(body.expectedVersion(), body.decision(),
                body.reason(), body.evidenceId(), body.publication() == null ? null : body.publication().command()));
    }

    record AskBody(String question, String projectKey, String asOf, String ruleKey, UUID conversationId, Long expectedTurn) {
        Question command() {
            return new Question(question, KnowledgeController.project(projectKey), KnowledgeController.time(asOf), ruleKey,
                    conversationId, expectedTurn);
        }
    }

    record DecisionBody(long expectedVersion, Decision decision, String reason, UUID evidenceId, PublicationBody publication) {
    }

    record PublicationBody(UUID documentId, UUID versionId, UUID ruleVersionId, Long expectedRevision,
                           String effectiveFrom, String effectiveTo) {
        Publication command() {
            return new Publication(documentId, versionId, ruleVersionId, expectedRevision,
                    KnowledgeController.time(effectiveFrom), KnowledgeController.time(effectiveTo));
        }
    }
}
