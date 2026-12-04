package cn.knowledgeharness.runtime;

import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SourceRole;
import cn.knowledgeharness.retrieval.KnowledgeSearch;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.INVALID_REQUEST;
import static cn.knowledgeharness.retrieval.SearchModel.*;
import static cn.knowledgeharness.runtime.AgentModel.*;
import static cn.knowledgeharness.runtime.AgentCheckpoints.*;
import static cn.knowledgeharness.runtime.AnswerModel.*;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

public final class AgentWorkflow {

    private static final int MAX_EXCERPTS = 14;
    private static final int MAX_CLAIMS = 3;
    private static final int MAX_POLICIES_PER_CHECK = 6;
    private final KnowledgeCatalog catalog;
    private final KnowledgeSearch search;
    private final AnswerModel model;
    private final QuestionPlanner planner;
    private final GroundedPresentation presentation;
    private final AgentRunLog log;
    private final AgentCheckpoints checkpoints;
    private final ObjectMapper json;
    private final CompiledGraph graph;

    public AgentWorkflow(KnowledgeCatalog catalog, KnowledgeSearch search, AnswerModel model,
                         AgentRunLog log, AgentCheckpoints checkpoints, ObjectMapper json) throws GraphStateException {
        this.catalog = catalog;
        this.search = search;
        this.model = model;
        this.planner = new QuestionPlanner(model, search);
        this.presentation = new GroundedPresentation(model);
        this.log = log;
        this.checkpoints = checkpoints;
        this.json = json;
        this.graph = compile();
    }

    public Answer ask(String subject, Question request) {
        return ask(subject, request, ignored -> { });
    }

    public Answer ask(String subject, Question request, Consumer<UUID> onStarted) {
        return start(subject, request, null, onStarted);
    }

    /** Read-only replay for a trusted, persisted regression job. */
    public Answer evaluate(String subject, Question request, long revision) {
        if (request.asOf() == null || revision < 0) {
            throw invalid("Regression replay needs a fixed publication revision and query time.");
        }
        return start(subject, request, revision, ignored -> { });
    }

    private Answer start(String subject, Question request, Long revision, Consumer<UUID> onStarted) {
        if (request.question() == null || request.question().isBlank() || request.question().length() > 500
                || request.question().indexOf('\0') >= 0 || (request.ruleKey() != null
                && !request.ruleKey().matches("[a-z][a-z0-9_]{0,63}"))) {
            throw new KnowledgeException(INVALID_REQUEST, "Use a question of 1–500 characters and a valid rule key.");
        }
        if (request.conversationId() == null ? request.expectedTurn() != null
                : request.expectedTurn() == null || request.expectedTurn() < 0 || revision != null) {
            throw invalid("Provide a conversation ID and its last turn number together.");
        }
        var options = projectOptions(subject);
        String requested = request.projectKey();
        boolean ambiguous = requested == null && options.size() > 1;
        String project = requested == null ? options.size() == 1 ? options.getFirst().projectKey() : null
                : "GLOBAL".equals(requested) ? null : requested;
        var snapshot = search.snapshot(subject, project, request.asOf());
        if (revision != null) {
            if (revision > snapshot.revision()) {
                throw invalid("Unknown publication revision.");
            }
            snapshot = new Snapshot(revision, snapshot.asOf());
        }
        var checkpoint = new Checkpoint(request.ruleKey(), request.asOf(), List.of(), ambiguous, false, null,
                List.of(), null, null, null);
        var taskId = UUID.randomUUID();
        String question = request.question().strip();
        var memory = AgentConversations.Context.NONE;
        if (revision == null) {
            if (request.conversationId() == null) {
                log.start(taskId, subject, question, project, snapshot, checkpoint, requested != null);
            } else {
                boolean contextRequested = ConversationMemory.needsPreviousTurn(question, options, requested != null);
                log.append(taskId, subject, question, project, snapshot, checkpoint, requested != null,
                        request.conversationId(), request.expectedTurn(), contextRequested);
            }
            onStarted.accept(taskId);
            if (request.conversationId() != null) memory = log.conversationContext(taskId, subject);
        }
        return execute(new Context(taskId, subject, question, scope(project, options), checkpoint, snapshot, options,
                0, revision != null, requested != null, List.of(), Map.of(), null, memory));
    }

    void resume(SavedTask task) {
        var checkpoint = task.checkpoint();
        try {
            search.requireVisibleScope(task.subject(), task.project());
            var snapshot = new Snapshot(task.revision(), task.asOf());
            var options = projectOptions(task.subject());
            execute(new Context(task.taskId(), task.subject(), task.question(), scope(task.project(), options), checkpoint, snapshot,
                    options, task.version(), false, task.scopeExplicit(), List.of(), Map.of(), null,
                    log.conversationContext(task.taskId(), task.subject())));
        } catch (KnowledgeException failure) {
            log.finish(task.taskId(), task.version(), "FAILED", task.revision());
            throw failure;
        }
    }

    public void recoverNext() {
        checkpoints.claimExpired().ifPresent(this::resume);
    }

    List<ProjectOption> projectOptions(String subject) {
        return catalog.visibleSpaces(subject).stream().filter(space -> space.projectKey() != null)
                .map(space -> new ProjectOption(space.projectKey(), space.displayName(), space.routing())).toList();
    }

    private static Scope scope(String project, List<ProjectOption> options) {
        if (project == null) {
            return new Scope(null, null);
        }
        return new Scope(project, options.stream().filter(option -> project.equals(option.projectKey()))
                .map(ProjectOption::displayName).findFirst().orElse(project));
    }

    private static KnowledgeException invalid(String message) {
        return new KnowledgeException(INVALID_REQUEST, message);
    }

    private Answer execute(Context context) {
        try {
            var config = RunnableConfig.builder().threadId(context.id() + ":" + context.version()).build();
            var result = graph.invoke(Map.of("context", encode(context), "plan", encode(QueryPlan.initial(context.question()))),
                    config).orElseThrow();
            var answer = value(result, "answer", Answer.class);
            if (!context.id().equals(answer.taskId())) {
                throw new IllegalStateException("Returned agent state belongs to a different task.");
            }
            return answer;
        } catch (RuntimeException failure) {
            if (!context.replay()) {
                log.finish(context.id(), context.version(), "FAILED", context.snapshot().revision());
            }
            throw failure;
        }
    }

    private CompiledGraph compile() throws GraphStateException {
        var workflow = new StateGraph("evidence_qa", () -> Map.ofEntries(
                Map.entry("context", KeyStrategy.REPLACE), Map.entry("retrieval", KeyStrategy.REPLACE),
                Map.entry("screened", KeyStrategy.REPLACE), Map.entry("draft", KeyStrategy.REPLACE),
                Map.entry("answer", KeyStrategy.REPLACE), Map.entry("plan", KeyStrategy.REPLACE),
                Map.entry("expandable", KeyStrategy.REPLACE), Map.entry("best", KeyStrategy.REPLACE),
                Map.entry("intent", KeyStrategy.REPLACE), Map.entry("verified_duration", KeyStrategy.REPLACE)));
        node(workflow, "entry", state -> new Step(Map.of(), context(state).version() == 0 ? "NEW" : "CHECKPOINT_LOADED"));
        node(workflow, "resolve_context", this::resolveRequest);
        node(workflow, "resume_context", this::resolveRequest);
        node(workflow, "clarify", this::clarificationNode);
        node(workflow, "compare", this::compare);
        node(workflow, "retrieve", this::retrieve);
        node(workflow, "evaluate_evidence", this::evaluate);
        node(workflow, "generate_answer", this::generate);
        node(workflow, "validate_citation", this::validate);
        node(workflow, "expand_query", this::expand);
        node(workflow, "request_confirmation", state -> new Step(Map.of(), "PROJECT_OWNER_REQUIRED"));
        workflow.addNode("complete", node_async(this::finish));
        workflow.addEdge(StateGraph.START, "entry");
        workflow.addConditionalEdges("entry", edge_async(state -> context(state).version() == 0 ? "new" : "resume"),
                Map.of("new", "resolve_context", "resume", "resume_context"));
        for (String entry : List.of("resolve_context", "resume_context")) {
            workflow.addConditionalEdges(entry, edge_async(state -> {
                if (intent(state) == Intent.CONVERSATION || state.value("answer").isPresent()) {
                    return "complete";
                }
                var checkpoint = context(state).checkpoint();
                if (checkpoint.scopeNeeded() || checkpoint.reviewerAsked()) return "ask";
                return context(state).targets().size() > 1 ? "compare" : "scoped";
            }), Map.of("ask", "clarify", "scoped", "retrieve", "compare", "compare", "complete", "complete"));
        }
        workflow.addEdge("compare", "complete");
        workflow.addEdge("clarify", "complete");
        workflow.addEdge("retrieve", "evaluate_evidence");
        workflow.addConditionalEdges("evaluate_evidence",
                edge_async(state -> state.value("answer").filter("null"::equals).isPresent()
                        || state.value("answer").isEmpty() ? "generate" : next(state)),
                Map.of("complete", "complete", "generate", "generate_answer", "expand", "expand_query",
                        "confirm", "request_confirmation"));
        workflow.addEdge("generate_answer", "validate_citation");
        workflow.addConditionalEdges("validate_citation", edge_async(this::next),
                Map.of("complete", "complete", "expand", "expand_query", "confirm", "request_confirmation"));
        workflow.addConditionalEdges("expand_query", edge_async(state -> value(state, "plan", QueryPlan.class).query().isEmpty()
                ? "done" : "query"), Map.of("done", "complete", "query", "retrieve"));
        workflow.addEdge("request_confirmation", "complete");
        workflow.addEdge("complete", StateGraph.END);
        return workflow.compile(CompileConfig.builder().saverConfig(new SaverConfig()).recursionLimit(32).build());
    }

    private Step resolveRequest(OverAllState state) {
        var context = context(state);
        var checkpoint = context.checkpoint();
        String outcome = context.version() > 0 ? "RESUMED" : checkpoint.scopeNeeded() ? "AMBIGUOUS" : "SCOPED";
        if (checkpoint.reviewerAsked() || checkpoint.decision() != null
                || (checkpoint.ruleKey() != null && context.scopeExplicit() && checkpoint.requestedTime() != null)) {
            return new Step(Map.of(), outcome);
        }
        var memory = context.memory();
        boolean usable = memory.available() && QuestionPlanner.identifiers(memory.userTopic()).size() < 2;
        if (memory.requested() && !usable && checkpoint.replies().isEmpty()) {
            var answer = result(context, Status.WAITING_CLARIFICATION, null, List.of(), List.of(),
                    "你指的是哪个事项？请补充项目名、记录编号或具体问题。");
            return stored("answer", answer, "CONVERSATION_CONTEXT_NEEDED");
        }
        boolean inherited = context.usesTopic();
        Scope inputScope = inherited ? scope(memory.projectKey(), context.options()) : context.scope();
        var plan = planner.plan(context.subject(), context.questionWithReplies(), context.currentQuestion(), inputScope, context.options(),
                context.scopeExplicit() || inherited, checkpoint.scopeNeeded(), checkpoint.requestedTime(), checkpoint.ruleKey(),
                context.snapshot());
        if (plan.intent() == Intent.CONVERSATION) {
            var answer = result(context, Status.GUIDANCE, null, List.of(), List.of(),
                    "你好，我可以帮你查项目业务、进展和规则，也可以带你查看原始资料。你想了解哪个项目或哪件事？");
            return new Step(Map.of("intent", plan.intent().name(), "answer", encode(answer)), plan.intent().name());
        }
        var at = plan.effectiveAt() == null ? checkpoint.requestedTime() : plan.effectiveAt();
        var snapshot = plan.effectiveAt() == null ? context.snapshot() : new Snapshot(context.snapshot().revision(), at);
        Scope scope = inputScope;
        if (plan.targets().size() == 1) {
            String key = plan.targets().getFirst();
            scope = scope("GLOBAL".equals(key) ? null : key, context.options());
        }
        if (plan.needsScope() || plan.targets().size() > 1) scope = new Scope(null, null);
        var planned = new Checkpoint(plan.ruleKey(), at, checkpoint.replies(), plan.needsScope(), false,
                null, checkpoint.disputed(), checkpoint.officialEvidenceId(), null, null);
        var next = new Context(context.id(), context.subject(), context.question(), scope, planned, snapshot, context.options(),
                context.version(), context.replay(), context.scopeExplicit(), plan.targets(), plan.branchQuestions(),
                plan.eventDate(), memory);
        String route = plan.needsScope() ? "AMBIGUOUS" : plan.targets().size() > 1 ? "COMPARISON"
                : inherited ? "CONVERSATION_CONTEXT_INHERITED"
                : plan.ruleKey() != null ? "REGISTERED_RULE" : plan.targets().size() == 1 ? "SCOPE_INFERRED"
                : plan.intent() == Intent.KNOWLEDGE && !checkpoint.scopeNeeded() ? outcome : plan.intent().name();
        var query = plan.query() == null ? context.question() : plan.query().strip();
        if (memory.requested()) {
            query = ConversationMemory.searchQuery(next.currentQuestion(), inherited ? memory.userTopic() : null);
        }
        return new Step(Map.of("context", encode(next), "intent", plan.intent().name(), "plan", encode(QueryPlan.initial(query))), route);
    }

    private Step compare(OverAllState state) {
        var context = context(state);
        var claims = new ArrayList<Claim>();
        var citations = new LinkedHashMap<UUID, Citation>();
        var sections = new ArrayList<String>();
        int answered = 0;
        int supported = 0;
        boolean unavailable = false;
        String embedding = null;
        for (String target : context.targets()) {
            String project = "GLOBAL".equals(target) ? null : target;
            var scope = scope(project, context.options());
            var evidenceScope = context.scopeExplicit() ? new Scope(null, scope.name()) : scope;
            var question = context.branchQuestions().getOrDefault(target, context.question());
            var answer = compareProject(context, evidenceScope, question);
            if (answer.status() == Status.INSUFFICIENT && !question.equals(context.question())) {
                answer = compareProject(context, evidenceScope, context.question());
            }
            if (!context.replay() && !answer.citations().isEmpty()) {
                var ids = Set.copyOf(answer.citations().stream().map(Citation::evidenceId).toList());
                var verified = context.replay() || context.version() > 0
                        ? search.activeAt(context.subject(), evidenceScope.key(), context.snapshot(), ids)
                        : search.revalidate(context.subject(), evidenceScope.key(), context.snapshot().asOf(), ids);
                if (verified.size() != ids.size()) {
                    answer = result(context, Status.INSUFFICIENT, null, List.of(), List.of(), "取证期间发布状态发生变化，请重新查询。");
                }
            }
            event(context, "comparison_branch", answer.status().name(), 0);
            answered += answer.status() == Status.ANSWERED ? 1 : 0;
            supported += answer.status() == Status.ANSWERED || answer.status() == Status.PARTIAL ? 1 : 0;
            unavailable |= answer.status() == Status.UNAVAILABLE;
            embedding = answer.embeddingModel() == null ? embedding : answer.embeddingModel();
            sections.add((scope.name() == null ? "团队共享" : scope.name()) + "\n" + comparisonText(answer));
            if (answer.status() == Status.ANSWERED || answer.status() == Status.PARTIAL || answer.status() == Status.UNAVAILABLE) {
                claims.addAll(answer.claims());
                answer.citations().forEach(item -> citations.putIfAbsent(item.evidenceId(), item));
            }
        }
        for (String target : context.targets()) {
            var project = "GLOBAL".equals(target) ? null : target;
            search.requireVisibleScope(context.subject(), project);
        }
        Status status = answered == context.targets().size() ? Status.ANSWERED
                : supported > 0 ? Status.PARTIAL : unavailable ? Status.UNAVAILABLE : Status.INSUFFICIENT;
        var answer = new Answer(context.id(), status, null, List.of(), context.snapshot().asOf(), context.snapshot().revision(),
                model.modelId(), embedding, String.join("\n\n", sections), claims, List.copyOf(citations.values()),
                context.replay() ? null : "/api/agent/tasks/" + context.id() + "/events", context.version() + 1, null, null, context.targets());
        return stored("answer", answer, status.name());
    }

    private Answer compareProject(Context context, Scope scope, String question) {
        return execute(new Context(UUID.randomUUID(), context.subject(), question, scope, context.checkpoint(),
                context.snapshot(), context.options(), 0, true, true, List.of(), Map.of(), context.eventDate(),
                AgentConversations.Context.NONE));
    }

    private static String comparisonText(Answer answer) {
        return answer.status() == Status.WAITING_CONFIRMATION
                ? "该项目的执行口径需要负责人核对。可单独查询此项目以发起确认。" : answer.answer();
    }

    private static Intent intent(OverAllState state) {
        return state.<String>value("intent").map(Intent::valueOf).orElse(Intent.KNOWLEDGE);
    }

    private Step clarificationNode(OverAllState state) {
        var context = context(state);
        var checkpoint = context.checkpoint();
        if (checkpoint.scopeNeeded() && checkpoint.replies().size() >= 2) {
            return stored("answer", result(context, Status.INSUFFICIENT, null, List.of(), List.of(),
                    "仍缺少可确定的项目范围。请带上项目重新提交问题。"), "SCOPE_STILL_MISSING");
        }
        String prompt = checkpoint.reviewerAsked() ? checkpoint.reviewPrompt() : "请先选择要查询的项目或团队共享空间。";
        return stored("answer", result(context, Status.WAITING_CLARIFICATION, null, List.of(), List.of(), prompt), "WAITING");
    }

    private String next(OverAllState state) {
        var answer = value(state, "answer", Answer.class);
        if (answer.status() == Status.WAITING_CONFIRMATION) {
            return "confirm";
        }
        boolean smallBudget = value(state, "plan", QueryPlan.class).round() < 2;
        return smallBudget && state.value("expandable").filter("true"::equals).isPresent() ? "expand" : "complete";
    }

    private Map<String, Object> finish(OverAllState state) {
        var context = context(state);
        var answer = value(state, "answer", Answer.class);
        var checkpoint = context.checkpoint();
        if (answer.status() == Status.INSUFFICIENT && state.value("best").isPresent()) {
            var previouslySupported = value(state, "best", Answer.class);
            var ids = Set.copyOf(previouslySupported.citations().stream().map(Citation::evidenceId).toList());
            if (!ids.isEmpty() && verify(context, ids).size() == ids.size()) {
                answer = previouslySupported;
            }
        }
        if (context.targets().size() < 2 && state.value("verified_duration").isEmpty()) {
            answer = present(context, intent(state), answer);
            if (state.value("retrieval").isPresent()) {
                answer = appendVerifiedDuration(context, answer, value(state, "retrieval", Retrieval.class));
            }
        }
        if (context.replay()) {
            return Map.of("answer", encode(answer));
        }
        String kind = switch (answer.status()) {
            case WAITING_CLARIFICATION -> "CLARIFICATION";
            case WAITING_CONFIRMATION -> "CONFIRMATION";
            case PARTIAL, INSUFFICIENT, CONFLICT -> "MATERIAL";
            default -> null;
        };
        FollowUpDraft followup = kind == null || context.targets().size() > 1 ? null : new FollowUpDraft(UUID.randomUUID(), kind,
                kind.equals("MATERIAL") ? "核对原问题，补充能证明所问条件的项目资料。" : firstParagraph(answer.answer()));
        if (answer.status() == Status.WAITING_CONFIRMATION) {
            var ids = answer.citations().stream().map(Citation::evidenceId).toList();
            var retrieval = value(state, "retrieval", Retrieval.class);
            checkpoint = new Checkpoint(checkpoint.ruleKey(), checkpoint.requestedTime(), checkpoint.replies(), false, false,
                    null, ids, retrieval.rule() == null ? null : retrieval.rule().evidence().evidenceId(), null, null);
        }
        answer = new Answer(answer.taskId(), answer.status(), answer.projectKey(), answer.options(), answer.asOf(),
                answer.publicationRevision(), answer.chatModel(), answer.embeddingModel(), answer.answer(), answer.claims(),
                answer.citations(), answer.eventsUrl(), answer.stateVersion(), followup == null ? null : followup.id(),
                answer.ruleFact(), answer.projectKeys());
        checkpoints.save(context.id(), context.version(), checkpoint, answer, followup);
        return Map.of("answer", encode(answer));
    }

    private static String firstParagraph(String text) {
        return text.split("\n\n", 2)[0];
    }

    private void node(StateGraph workflow, String name, Function<OverAllState, Step> action) throws GraphStateException {
        workflow.addNode(name, node_async(state -> {
            long start = System.nanoTime();
            var context = context(state);
            Step step;
            try {
                step = action.apply(state);
            } catch (RuntimeException failure) {
                event(context, name, "FAILED", elapsed(start));
                throw failure;
            }
            event(context, name, step.outcome(), elapsed(start));
            return step.values();
        }));
    }

    private Step retrieve(OverAllState state) {
        var context = context(state);
        var plan = value(state, "plan", QueryPlan.class);
        if (context.ruleKey() != null) {
            RuleResult rule = search.findRule(context.subject(), context.project(), context.ruleKey(), context.snapshot())
                    .orElse(null);
            List<Evidence> disputed = rule == null || !Objects.equals(rule.evidence().projectKey(), context.project())
                    ? List.of() : search.ruleObservations(context.subject(), context.project(), context.ruleKey(), context.snapshot())
                    .stream().filter(row -> row.unit().equals(rule.unit()) && row.amount().compareTo(rule.amount()) != 0)
                    .map(RuleObservation::evidence).filter(item -> !item.evidenceId().equals(rule.evidence().evidenceId()))
                    .distinct().limit(2).toList();
            return stored("retrieval", new Retrieval(null, disputed, rule), rule == null ? "RULE_MISSING" : "RULE_FOUND");
        }
        var result = search.search(context.subject(), context.project(), plan.query(), Mode.HYBRID, 30,
                context.snapshot());
        var evidence = new LinkedHashMap<UUID, Evidence>();
        var identifiers = context.usesTopic() ? requestedIdentifiers(context) : List.<String>of();
        if (plan.round() == 0 && identifiers.size() == 1) {
            var exact = search.recordByIdentifier(context.subject(), context.project(), context.snapshot(), identifiers.getFirst());
            exact.forEach(item -> evidence.putIfAbsent(item.evidenceId(), item));
            event(context, "lookup_record", "EXACT_MATCH:" + exact.size(), 0);
        }
        result.hits().stream().limit(plan.round() == 0 ? 30 : 9).map(SearchHit::evidence)
                .forEach(item -> evidence.putIfAbsent(item.evidenceId(), item));
        String embeddingModel = result.embeddingModel();
        if (plan.round() > 0 && state.value("retrieval").isPresent()) {
            var previous = value(state, "retrieval", Retrieval.class);
            previous.evidence().forEach(item -> evidence.putIfAbsent(item.evidenceId(), item));
            if (embeddingModel == null && !previous.evidence().isEmpty()) embeddingModel = previous.embeddingModel();
        }
        String outcome = result.mode() == Mode.KEYWORD ? "KEYWORD_FALLBACK" : "HYBRID";
        return stored("retrieval", new Retrieval(embeddingModel, evidence.values().stream().limit(30).toList(),
                null), outcome + ":" + evidence.size());
    }

    private Step evaluate(OverAllState state) {
        var context = context(state);
        var retrieval = value(state, "retrieval", Retrieval.class);
        if (context.ruleKey() != null) {
            return stored("screened", retrieval, retrieval.rule() == null ? "INSUFFICIENT" : "FORMAL_RULE");
        }
        var decision = context.checkpoint().decision();
        if (decision == Decision.CONFIRM || decision == Decision.REJECT) {
            var selectedId = context.checkpoint().selectedEvidenceId();
            if (selectedId != null) {
                var evidence = verify(context, Set.of(selectedId));
                if (!evidence.isEmpty()) {
                    return stored("answer", result(context, Status.ANSWERED, retrieval, List.of(), evidence,
                            "项目负责人已确认采用该口径。"), "REVIEW_CONFIRMED");
                }
            }
            return stored("answer", result(context, Status.INSUFFICIENT, retrieval, List.of(), List.of(),
                    decision == Decision.REJECT ? "负责人驳回了争议口径，现有材料不足以给出结论。" : "确认的证据已失效，需要重新核对。"),
                    "REVIEW_RESOLVED_WITHOUT_EVIDENCE");
        }
        if (retrieval.embeddingModel() == null && retrieval.evidence().isEmpty()) {
            return stored("answer", result(context, Status.UNAVAILABLE, retrieval, List.of(), List.of(),
                    "语义检索暂不可用，关键词也没有找到相关资料。请稍后重试。"), "EMBEDDING_UNAVAILABLE");
        }
        if (context.usesTopic() && GroundedDuration.durationFollowUp(context.currentQuestion())) {
            var calculated = durationFollowUp(context, retrieval);
            if (calculated.isPresent()) {
                var value = calculated.orElseThrow();
                var answer = result(context, Status.ANSWERED, retrieval, List.of(value.claim()), value.evidence(), "");
                event(context, "calculate_duration", "VERIFIED", 0);
                return new Step(Map.of("answer", encode(answer), "verified_duration", "true"), "VERIFIED_DURATION");
            }
        }
        var candidates = retrieval.evidence().stream();
        if (intent(state) == Intent.RULE) {
            candidates = candidates.filter(item -> !"CHAT_LOG".equals(item.authority()) && !"MEETING_NOTE".equals(item.authority()))
                    .filter(item -> item.metadata() == null || item.metadata().role() == SourceRole.REFERENCE
                            || ("OFFICIAL_POLICY".equals(item.authority()) && item.metadata().role() == SourceRole.RELEASE));
        }
        if (intent(state) == Intent.PROJECT_OVERVIEW && context.project() != null) {
            candidates = candidates.filter(item -> context.project().equals(item.projectKey()));
        }
        if (intent(state) == Intent.PROJECT_PROGRESS) {
            var eventBoundary = context.eventDate() == null ? context.snapshot().asOf() : context.eventDate();
            var sorted = candidates.sorted(Comparator.comparing((Evidence source) ->
                    SourceDates.latestDate(source, eventBoundary.toLocalDate())).reversed()).toList();
            var projectMilestones = sorted.stream().filter(source -> context.project() != null
                    && context.project().equals(source.projectKey()) && source.metadata() != null
                    && source.metadata().role() == SourceRole.RELEASE).toList();
            candidates = (projectMilestones.isEmpty() || value(state, "plan", QueryPlan.class).round() > 0
                    ? sorted : projectMilestones).stream();
        }
        var requiredIdentifiers = requestedIdentifiers(context);
        if (!requiredIdentifiers.isEmpty()) {
            var all = candidates.toList();
            if (!coversIdentifiers(context.project(), all, requiredIdentifiers)) {
                return missingRecord(context, retrieval, requiredIdentifiers);
            }
            candidates = all.stream().sorted(Comparator.comparing(item ->
                    !coversAnyIdentifier(context.project(), item, requiredIdentifiers)));
        }
        var eligible = candidates.limit(MAX_EXCERPTS).toList();
        if (eligible.isEmpty()) {
            return expandable(result(context, Status.INSUFFICIENT, retrieval, List.of(), List.of(),
                    "指定项目和时间范围内缺少已发布的相关证据。"), "INSUFFICIENT", null);
        }
        return stored("screened", new Retrieval(retrieval.embeddingModel(), eligible, null), "CANDIDATES:" + eligible.size());
    }

    private Step generate(OverAllState state) {
        var context = context(state);
        var retrieval = value(state, "screened", Retrieval.class);
        if (context.ruleKey() != null) {
            return stored("draft", new Draft("FORMAL_RULE", List.of()), "RULE_REGISTRY");
        }
        if (model.modelId() == null) {
            return stored("draft", new Draft("UNAVAILABLE", List.of()), "MODEL_DISABLED");
        }
        try {
            return stored("draft", model.select(context.questionWithReplies(), context.scope(), context.snapshot().asOf(),
                    options(retrieval.evidence()), intent(state), false), "MODEL_OUTPUT");
        } catch (RuntimeException failure) {
            return stored("draft", new Draft("UNAVAILABLE", List.of()), "MODEL_UNAVAILABLE");
        }
    }

    private Step validate(OverAllState state) {
        var context = context(state);
        var retrieval = value(state, "screened", Retrieval.class);
        var draft = value(state, "draft", Draft.class);
        if (context.ruleKey() != null) {
            return validateRule(context, retrieval);
        }
        if (draft != null && "UNAVAILABLE".equals(draft.status())) {
            return stored("answer", result(context, Status.UNAVAILABLE, retrieval, List.of(), List.of(),
                    "回答模型暂不可用，请稍后重试。"), "MODEL_UNAVAILABLE");
        }
        if (!validDraft(draft, retrieval.evidence().size())) {
            event(context, "repair_draft", "INVALID_CITATION", 0);
            try {
                draft = model.select(context.questionWithReplies(), context.scope(), context.snapshot().asOf(),
                        options(retrieval.evidence()), intent(state), true);
            } catch (RuntimeException failure) {
                draft = null;
            }
        }
        if (!validDraft(draft, retrieval.evidence().size())) {
            return stored("answer", result(context, Status.INSUFFICIENT, retrieval, List.of(), List.of(),
                    "回答未通过引用校验，暂时无法给出可核对的结论。"), "REJECTED");
        }
        var selected = draft.evidence().stream().map(id -> retrieval.evidence().get(id - 1)).toList();
        if (!stillVisible(context, selected)) {
            return changed(context, retrieval);
        }
        Status status = Status.valueOf(draft.status());
        if (status == Status.ANSWERED || status == Status.PARTIAL) {
            var ids = requestedIdentifiers(context);
            if (!coversIdentifiers(context.project(), selected, ids)) return missingRecord(context, retrieval, ids);
            var review = reviewPolicies(context, retrieval, selected, value(state, "retrieval", Retrieval.class).evidence());
            if (review.isPresent()) return review.get();
        }
        if (status == Status.CONFLICT) {
            var conflicts = selected.stream().filter(item -> Objects.equals(item.projectKey(), context.project()))
                    .filter(item -> item.metadata() == null || (item.metadata().role() != SourceRole.PLAN
                            && item.metadata().role() != SourceRole.PROPOSAL)).toList();
            if (conflicts.size() >= 2) {
                return policyConfirmation(context, retrieval, conflicts);
            }
            return expandable(result(context, Status.INSUFFICIENT, retrieval, List.of(), List.of(),
                    "现有资料的范围或用途不同，需要补齐同一适用条件下的证据。"), "CONTRADICTION_NOT_COMPARABLE", draft);
        }
        String note = switch (status) {
            case PARTIAL -> "现有资料只能确认上述部分。";
            case INSUFFICIENT -> "已发布资料不足以支持这个结论。需要能够直接证明所问条件的项目记录。";
            default -> "";
        };
        var answer = result(context, status, retrieval, List.of(), selected, note);
        return status == Status.INSUFFICIENT || status == Status.PARTIAL ? expandable(answer, status.name(), draft)
                : stored("answer", answer, status.name());
    }

    private static List<String> requestedIdentifiers(Context context) {
        return context.options().stream().filter(option -> option.projectKey().equals(context.project())).findFirst()
                .map(option -> QuestionPlanner.identifiers(context.questionWithReplies()).stream()
                        .filter(id -> option.routing().identifierPrefixes().stream().anyMatch(id::startsWith)).toList())
                .orElseGet(List::of);
    }

    private static boolean coversIdentifiers(String project, List<Evidence> evidence, List<String> required) {
        return required.stream().allMatch(id -> evidence.stream()
                .anyMatch(item -> coversAnyIdentifier(project, item, List.of(id))));
    }

    private static boolean coversAnyIdentifier(String project, Evidence evidence, List<String> ids) {
        if (!Objects.equals(project, evidence.projectKey())) return false;
        var present = QuestionPlanner.identifiers(evidence.title() + " " + evidence.content());
        return ids.stream().anyMatch(present::contains);
    }

    private Step missingRecord(Context context, Retrieval retrieval, List<String> ids) {
        return expandable(result(context, Status.INSUFFICIENT, retrieval, List.of(), List.of(),
                "未找到编号 " + String.join("、", ids) + " 对应的记录。请补充相关截图、台账或原始记录。"),
                "MISSING_RECORD", new Draft("INSUFFICIENT", List.of(), ids.stream().limit(2).toList()));
    }

    private Optional<Step> reviewPolicies(Context context, Retrieval retrieval, List<Evidence> selected, List<Evidence> candidates) {
        if (context.project() == null) return Optional.empty();
        var policyIds = selected.stream().filter(item -> applicablePolicy(context, item))
                .map(Evidence::documentId).collect(java.util.stream.Collectors.toSet());
        if (policyIds.isEmpty()) return Optional.empty();
        var policies = new LinkedHashMap<UUID, Evidence>();
        java.util.stream.Stream.concat(selected.stream(), candidates.stream()).filter(item -> applicablePolicy(context, item))
                .forEach(item -> policies.putIfAbsent(item.documentId(), item));
        if (policies.size() < 2) return Optional.empty();
        var alternatives = policies.values().stream().limit(MAX_POLICIES_PER_CHECK).toList();
        if (!stillVisible(context, alternatives)) return Optional.of(changed(context, retrieval));
        List<Integer> ids;
        try {
            ids = model.conflictingPolicies(context.questionWithReplies(), context.scope(),
                    context.snapshot().asOf(), options(alternatives));
        } catch (RuntimeException failure) {
            ids = null;
        }
        if (ids != null && ids.isEmpty() && policies.size() == alternatives.size()) return Optional.empty();
        if (ids != null && ids.size() == 2 && !Objects.equals(ids.getFirst(), ids.getLast())
                && ids.stream().allMatch(id -> id != null && id >= 1 && id <= alternatives.size())) {
            var pair = ids.stream().map(id -> alternatives.get(id - 1)).toList();
            if (pair.stream().anyMatch(item -> policyIds.contains(item.documentId()))) {
                if (!stillVisible(context, pair)) return Optional.of(changed(context, retrieval));
                event(context, "policy_conflict_check", "CONFLICT", 0);
                return Optional.of(policyConfirmation(context, retrieval, pair));
            }
        }
        if (!stillVisible(context, alternatives)) return Optional.of(changed(context, retrieval));
        event(context, "policy_conflict_check", "UNVERIFIED", 0);
        return Optional.of(stored("answer", result(context, Status.WAITING_CONFIRMATION, retrieval, List.of(), alternatives,
                "找到了多份生效中的正式文件，还没核清这次应按哪条执行。请项目负责人核对适用条件。"), "POLICY_REVIEW_REQUIRED"));
    }

    private static boolean applicablePolicy(Context context, Evidence item) {
        var at = context.snapshot().asOf();
        return "OFFICIAL_POLICY".equals(item.authority()) && context.project().equals(item.projectKey())
                && (item.effectiveFrom() == null || !at.isBefore(item.effectiveFrom()))
                && (item.effectiveTo() == null || at.isBefore(item.effectiveTo()))
                && (item.metadata() == null || item.metadata().role() == SourceRole.REFERENCE
                        || item.metadata().role() == SourceRole.RELEASE);
    }

    private Step policyConfirmation(Context context, Retrieval retrieval, List<Evidence> conflicts) {
        long started = System.nanoTime();
        var summary = presentation.summarizeConflict(context.questionWithReplies(), context.scope(), options(conflicts));
        if (!stillVisible(context, conflicts)) return changed(context, retrieval);
        var claims = summary.map(statements -> statements.stream()
                .map(statement -> new Claim(statement.text(),
                        conflicts.get(statement.sources().getFirst() - 1).evidenceId())).toList())
                .orElseGet(() -> conflicts.stream().map(source ->
                        new Claim("查看《" + source.title() + "》", source.evidenceId())).toList());
        event(context, "present_conflict", summary.isPresent() ? "GROUNDED_SUMMARY" : "REFERENCE_LIST", elapsed(started));
        return stored("answer", result(context, Status.WAITING_CONFIRMATION, retrieval, claims, conflicts,
                "资料里的说法有冲突，需要项目负责人确认。"), "CONFLICT_REVIEW_REQUIRED");
    }

    private Step validateRule(Context context, Retrieval retrieval) {
        var rule = retrieval.rule();
        if (rule == null) {
            return stored("answer", result(context, Status.INSUFFICIENT, retrieval, List.of(), List.of(),
                    "指定范围内未找到已发布的正式规则。"), "RULE_MISSING");
        }
        var current = context.replay() || context.version() > 0 ? context.snapshot()
                : search.snapshot(context.subject(), context.project(), context.snapshot().asOf());
        var confirmed = search.findRule(context.subject(), context.project(), context.ruleKey(), current);
        if (confirmed.isEmpty() || !confirmed.get().ruleVersionId().equals(rule.ruleVersionId())) {
            return changed(context, retrieval);
        }
        var checkpoint = context.checkpoint();
        boolean reviewed = checkpoint.decision() == Decision.CONFIRM || checkpoint.decision() == Decision.REJECT;
        boolean sameObservations = retrieval.evidence().stream().map(Evidence::evidenceId).allMatch(checkpoint.disputed()::contains);
        boolean ruleStillSelected = checkpoint.selectedEvidenceId() == null
                || checkpoint.selectedEvidenceId().equals(rule.evidence().evidenceId());
        if (!retrieval.evidence().isEmpty() && !(reviewed && sameObservations && ruleStillSelected)) {
            var conflict = new ArrayList<Evidence>();
            conflict.add(rule.evidence());
            conflict.addAll(retrieval.evidence());
            if (!stillVisible(context, conflict)) {
                return changed(context, retrieval);
            }
            return stored("answer", result(context, Status.WAITING_CONFIRMATION, retrieval, List.of(), conflict,
                    "该项目的已发布规则与适用期内的实际观测不一致。已提交负责人确认，登记规则继续保持原状态。"),
                    "RULE_OBSERVATION_CONFLICT");
        }
        var claim = new Claim("查询时点的登记值为 " + rule.amount().stripTrailingZeros().toPlainString()
                + " " + rule.unit() + "。", rule.evidence().evidenceId());
        return stored("answer", result(context, Status.ANSWERED, retrieval, List.of(claim), List.of(rule.evidence()),
                        formalRuleReviewNote(checkpoint.decision())),
                reviewed ? "FORMAL_RULE_AFTER_REVIEW" : "FORMAL_RULE_VERIFIED");
    }

    private static String formalRuleReviewNote(Decision decision) {
        if (decision == Decision.REJECT) return "负责人驳回采用争议观测，以下为已生效的登记规则。";
        if (decision == Decision.CONFIRM) return "负责人已确认，以下为查询时点适用的正式规则。";
        return "";
    }

    private Step expandable(Answer answer, String outcome, Draft draft) {
        return new Step(Map.of("answer", encode(answer), "expandable", "true", "draft", encode(draft)), outcome);
    }

    private Step expand(OverAllState state) {
        var context = context(state);
        var prior = value(state, "plan", QueryPlan.class);
        var answer = value(state, "answer", Answer.class);
        var draft = state.value("draft").isEmpty() ? null : value(state, "draft", Draft.class);
        List<String> suggestions = draft == null || draft.searchQueries() == null ? List.of() : draft.searchQueries();
        var alternatives = new ArrayList<>(suggestions.stream().limit(4).toList());
        if (prior.round() == 0 && intent(state) != Intent.KNOWLEDGE) {
            alternatives.addFirst(context.question());
        }
        if (prior.round() == 0 && !context.checkpoint().replies().isEmpty()) {
            alternatives.addAll(context.checkpoint().replies());
        }
        alternatives.add(context.questionWithReplies());
        if (context.scope().name() != null) {
            alternatives.add(context.scope().name() + " " + context.question());
        }
        var used = new ArrayList<>(prior.used());
        String query = alternatives.stream().filter(Objects::nonNull).map(String::strip)
                .filter(item -> !item.isBlank() && item.length() <= 500 && item.indexOf('\0') < 0)
                .filter(item -> !used.contains(normalized(item))).findFirst().orElse(null);
        if (query == null) {
            // Carry an empty query to evaluate the current safe answer without another search.
            return new Step(Map.of("plan", encode(new QueryPlan("", used, 2)), "expandable", "false"), "NO_DISTINCT_QUERY");
        }
        used.add(normalized(query));
        var updates = new java.util.HashMap<String, Object>();
        updates.put("plan", encode(new QueryPlan(query, used, prior.round() + 1)));
        updates.put("answer", "null");
        updates.put("expandable", "false");
        if (answer.status() == Status.PARTIAL && (state.value("best").isEmpty()
                || answer.citations().size() >= value(state, "best", Answer.class).citations().size())) {
            updates.put("best", encode(answer));
        }
        return new Step(updates, "ROUND_" + (prior.round() + 1));
    }

    private static String normalized(String query) {
        return query.replaceAll("[\\p{P}\\s]+", "").toLowerCase(java.util.Locale.ROOT);
    }

    private Step changed(Context context, Retrieval retrieval) {
        return stored("answer", result(context, Status.INSUFFICIENT, retrieval, List.of(), List.of(),
                "取证期间发布状态发生变化，请重新查询。"), "EVIDENCE_CHANGED");
    }

    private boolean stillVisible(Context context, List<Evidence> selected) {
        var ids = Set.copyOf(selected.stream().map(Evidence::evidenceId).toList());
        return verify(context, ids).size() == ids.size();
    }

    private List<Evidence> verify(Context context, Set<UUID> ids) {
        return context.replay() || context.version() > 0 ? search.activeAt(context.subject(), context.project(), context.snapshot(), ids)
                : search.revalidate(context.subject(), context.project(), context.snapshot().asOf(), ids);
    }

    private void event(Context context, String node, String outcome, long elapsedMs) {
        if (!context.replay()) {
            log.step(context.id(), context.version(), node, outcome, elapsedMs);
        }
    }

    private static boolean validDraft(Draft draft, int candidates) {
        if (draft == null || draft.status() == null || draft.evidence() == null) {
            return false;
        }
        int count = draft.evidence().size();
        boolean countMatches = switch (draft.status()) {
            case "ANSWERED", "PARTIAL" -> count >= 1 && count <= MAX_CLAIMS;
            case "CONFLICT" -> count >= 2 && count <= MAX_CLAIMS;
            case "INSUFFICIENT" -> count == 0;
            default -> false;
        };
        return countMatches && new HashSet<>(draft.evidence()).size() == count
                && draft.evidence().stream().allMatch(id -> id != null && id >= 1 && id <= candidates);
    }

    private Answer present(Context context, Intent intent, Answer answer) {
        if (answer.citations().isEmpty() || (answer.status() != Status.ANSWERED && answer.status() != Status.PARTIAL)) {
            return answer;
        }
        long start = System.nanoTime();
        var ids = Set.copyOf(answer.citations().stream().map(Citation::evidenceId).toList());
        var current = new LinkedHashMap<UUID, Evidence>();
        verify(context, ids).forEach(item -> current.put(item.evidenceId(), item));
        if (!current.keySet().containsAll(ids)) {
            return presentationEvidenceChanged(context, start);
        }
        var selected = answer.citations().stream().map(item -> current.get(item.evidenceId())).toList();
        var summary = presentation.summarize(context.questionWithReplies(), context.scope(), context.snapshot().asOf(),
                intent, options(selected));
        var rule = answer.ruleFact();
        if (rule != null) {
            var ruleValue = Pattern.compile("(?<![\\d.])" + Pattern.quote(rule.amount().stripTrailingZeros().toPlainString())
                    + "\\s*" + Pattern.quote(rule.unit()), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            summary = summary.filter(statements -> statements.stream().anyMatch(statement -> ruleValue.matcher(statement.text()).find()));
        }

        var claims = summary.map(statements -> statements.stream().map(statement -> {
            var sources = statement.sources().stream().map(number -> selected.get(number - 1).evidenceId()).distinct().toList();
            return new Claim(statement.text(), sources.getFirst(), sources);
        }).toList()).orElseGet(List::of);
        var used = summary.isPresent() ? claims.stream().flatMap(claim -> claim.evidenceIds().stream()).collect(java.util.stream.Collectors.toSet()) : ids;
        if (verify(context, used).size() != used.size()) {
            return presentationEvidenceChanged(context, start);
        }
        if (summary.isEmpty() && rule != null) {
            event(context, "present_answer", "REGISTERED_RULE_VALUE", elapsed(start));
            return answer;
        }

        var paragraphs = new ArrayList<String>();
        var status = answer.status();
        String note = rule == null ? answer.answer() : formalRuleReviewNote(context.checkpoint().decision());
        if (summary.isPresent()) {
            if (status == Status.ANSWERED && !note.isBlank()) paragraphs.add(note);
            claims.stream().map(Claim::text).forEach(paragraphs::add);
            if (status == Status.PARTIAL) paragraphs.add(note);
        } else {
            if (status == Status.ANSWERED && !note.isBlank()) paragraphs.add(note);
            paragraphs.add("暂时无法生成可核实的回答。你可以点开「引用证据」查看相关资料，或稍后重试。");
            status = Status.UNAVAILABLE;
        }
        event(context, "present_answer", summary.isPresent() ? "GROUNDED_SUMMARY" : "SUMMARY_UNVERIFIED", elapsed(start));
        return new Answer(answer.taskId(), status, answer.projectKey(), answer.options(), answer.asOf(),
                answer.publicationRevision(), answer.chatModel(), answer.embeddingModel(), String.join("\n\n", paragraphs), claims,
                answer.citations().stream().filter(citation -> used.contains(citation.evidenceId())).toList(),
                answer.eventsUrl(), answer.stateVersion(), answer.followUpId(), rule, answer.projectKeys());
    }

    private Answer appendVerifiedDuration(Context context, Answer answer, Retrieval retrieval) {
        if ((answer.status() != Status.ANSWERED && answer.status() != Status.PARTIAL && answer.status() != Status.UNAVAILABLE)
                || answer.citations().isEmpty() || !GroundedDuration.requested(context.currentQuestion())) return answer;
        var ids = requestedIdentifiers(context);
        if (ids.size() != 1) return answer;
        var citedVersions = answer.citations().stream().map(Citation::versionId).collect(java.util.stream.Collectors.toSet());
        var record = retrieval.evidence().stream().filter(item -> citedVersions.contains(item.versionId())
                && coversAnyIdentifier(context.project(), item, ids)).findFirst();
        if (record.isEmpty()) return answer;
        var calculation = calculateDuration(context, retrieval, record.orElseThrow(), true);
        if (calculation.isEmpty()) return answer;
        var value = calculation.orElseThrow();
        var citations = new LinkedHashMap<UUID, Citation>();
        answer.citations().forEach(item -> citations.put(item.evidenceId(), item));
        value.evidence().stream().map(AgentWorkflow::citation).forEach(item -> citations.putIfAbsent(item.evidenceId(), item));
        var claims = new ArrayList<>(answer.claims());
        claims.add(value.claim());
        event(context, "calculate_duration", "VERIFIED", 0);
        boolean summaryUnavailable = answer.status() == Status.UNAVAILABLE;
        String body = summaryUnavailable ? value.claim().text() + "\n\n其余内容暂时无法核验。"
                : answer.answer() + "\n\n" + value.claim().text();
        return new Answer(answer.taskId(), summaryUnavailable ? Status.PARTIAL : answer.status(), answer.projectKey(),
                answer.options(), answer.asOf(), answer.publicationRevision(), answer.chatModel(), answer.embeddingModel(),
                body, claims, List.copyOf(citations.values()),
                answer.eventsUrl(), answer.stateVersion(), answer.followUpId(), answer.ruleFact(), answer.projectKeys());
    }

    private Optional<VerifiedDuration> durationFollowUp(Context context, Retrieval retrieval) {
        var ids = requestedIdentifiers(context);
        if (ids.size() != 1) return Optional.empty();
        var versions = new LinkedHashMap<UUID, Evidence>();
        retrieval.evidence().stream().filter(item -> coversAnyIdentifier(context.project(), item, ids))
                .forEach(item -> versions.putIfAbsent(item.versionId(), item));
        if (versions.size() > 3) return Optional.empty();
        var values = versions.values().stream().map(item -> calculateDuration(context, retrieval, item, false))
                .flatMap(Optional::stream).toList();
        return values.stream().map(item -> item.claim().text()).distinct().count() == 1
                ? values.stream().findFirst() : Optional.empty();
    }

    private Optional<VerifiedDuration> calculateDuration(Context context, Retrieval retrieval, Evidence representative,
                                                         boolean allowModel) {
        try {
            var related = new java.util.LinkedHashSet<UUID>();
            retrieval.evidence().stream().filter(item -> representative.versionId().equals(item.versionId())
                    && GroundedDuration.containsTimestamp(item.content())).map(Evidence::evidenceId).forEach(related::add);
            catalog.chunks(context.subject(), representative.documentId(), representative.versionId()).stream()
                    .filter(chunk -> GroundedDuration.containsTimestamp(chunk.content())).limit(8)
                    .map(cn.knowledgeharness.knowledge.catalog.KnowledgeModel.ChunkView::chunkId).forEach(related::add);
            var records = verify(context, Set.copyOf(related)).stream().limit(8).toList();
            if (records.isEmpty()) return Optional.empty();
            var candidates = new ArrayList<>(records);
            retrieval.evidence().stream().filter(item -> context.project().equals(item.projectKey())
                            && "OFFICIAL_POLICY".equals(item.authority()) && !records.contains(item))
                    .limit(4).forEach(candidates::add);
            var excerpts = options(candidates);
            var inputs = GroundedDuration.labeledInputs(context.questionWithReplies(), excerpts, records.size());
            if (inputs == null && allowModel) inputs = model.durationInputs(context.questionWithReplies(), context.scope(), excerpts);
            if (inputs == null || inputs.start() == null || inputs.end() == null
                    || inputs.start().source() < 1 || inputs.end().source() < 1
                    || inputs.start().source() > records.size() || inputs.end().source() > records.size()) return Optional.empty();
            if (!records.get(inputs.start().source() - 1).versionId()
                    .equals(records.get(inputs.end().source() - 1).versionId())) return Optional.empty();
            if (inputs.limit() != null && (inputs.limit().source() <= records.size()
                    || !allowModel && !context.currentQuestion().contains("超时"))) {
                inputs = new DurationInputs(inputs.start(), inputs.end(), null);
            }
            var calculation = GroundedDuration.calculate(inputs, excerpts);
            if (calculation.isEmpty()) return Optional.empty();
            var computed = calculation.orElseThrow();
            var cited = computed.sources().stream().map(id -> candidates.get(id - 1)).toList();
            if (!stillVisible(context, cited)) return Optional.empty();
            var used = cited.stream().map(Evidence::evidenceId).toList();
            return Optional.of(new VerifiedDuration(new Claim(computed.text(), used.getFirst(), used), cited));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    private record VerifiedDuration(Claim claim, List<Evidence> evidence) { }

    private Answer presentationEvidenceChanged(Context context, long start) {
        event(context, "present_answer", "EVIDENCE_CHANGED", elapsed(start));
        return result(context, Status.INSUFFICIENT, null, List.of(), List.of(), "取证期间发布状态发生变化，请重新查询。");
    }

    private static List<SourceExcerpt> options(List<Evidence> evidence) {
        var result = new ArrayList<SourceExcerpt>();
        for (var item : evidence) {
            String sourceKind = item.metadata() == null ? null : item.metadata().role().name();
            result.add(new SourceExcerpt(result.size() + 1, item.title(), item.projectKey() == null ? "GLOBAL" : item.projectKey(),
                    item.authority(), sourceKind, item.effectiveFrom(), item.effectiveTo(), item.content()));
        }
        return result;
    }

    private Answer result(Context context, Status status, Retrieval retrieval, List<Claim> claims,
                          List<Evidence> evidence, String note) {
        var parts = new ArrayList<String>();
        if (!note.isEmpty()) {
            parts.add(note);
        }
        claims.forEach(claim -> parts.add(claim.text()));
        var citations = evidence.stream().map(AgentWorkflow::citation).toList();
        var rule = retrieval == null ? null : retrieval.rule();
        RuleFact fact = rule != null && status == Status.ANSWERED
                ? new RuleFact(rule.ruleKey(), rule.ruleVersionId(), rule.amount(), rule.unit()) : null;
        return new Answer(context.id(), status, context.project(), status == Status.WAITING_CLARIFICATION && context.checkpoint().scopeNeeded()
                ? context.options() : List.of(), context.snapshot().asOf(),
                context.snapshot().revision(), model.modelId(), retrieval == null ? null : retrieval.embeddingModel(),
                String.join("\n\n", parts), claims, citations, context.replay() ? null : "/api/agent/tasks/" + context.id() + "/events",
                context.version() + 1, null, fact);
    }

    private static Citation citation(Evidence item) {
        return new Citation(item.evidenceId(), item.documentId(), item.versionId(), item.versionNo(), item.title(),
                item.scope(), item.projectKey(), item.anchor(), item.source(), item.metadata() == null ? null : item.metadata().url(),
                item.sourceNote() != null ? item.sourceNote() : item.metadata() == null ? null : item.metadata().locator(),
                item.content());
    }

    private Context context(OverAllState state) {
        return value(state, "context", Context.class);
    }

    private Step stored(String key, Object value, String outcome) {
        return new Step(Map.of(key, encode(value)), outcome);
    }

    private String encode(Object value) {
        try {
            return json.writer().without(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Agent state could not be encoded.", failure);
        }
    }

    private <T> T value(OverAllState state, String key, Class<T> type) {
        try {
            return json.readerFor(type).without(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
                    .readValue((String) state.value(key).orElseThrow());
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Agent state could not be decoded.", failure);
        }
    }

    private static long elapsed(long began) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
    }

    private record Context(UUID id, String subject, String question, Scope scope, Checkpoint checkpoint,
                           Snapshot snapshot, List<ProjectOption> options, long version, boolean replay,
                           boolean scopeExplicit, List<String> targets, Map<String, String> branchQuestions,
                           OffsetDateTime eventDate, AgentConversations.Context memory) {
        Context {
            if (memory == null) memory = AgentConversations.Context.NONE;
        }

        String project() {
            return scope.key();
        }

        String ruleKey() {
            return checkpoint.ruleKey();
        }

        String currentQuestion() {
            return checkpoint.replies().isEmpty() ? question
                    : question + "\n用户补充：" + String.join("\n", checkpoint.replies());
        }

        String questionWithReplies() {
            return usesTopic() ? ConversationMemory.addTopic(currentQuestion(), memory.userTopic()) : currentQuestion();
        }

        boolean usesTopic() {
            return memory.available() && checkpoint.replies().isEmpty()
                    && (!scopeExplicit || java.util.Objects.equals(scope.key(), memory.projectKey()));
        }
    }

    private record QueryPlan(String query, List<String> used, int round) {
        static QueryPlan initial(String question) {
            return new QueryPlan(question, List.of(normalized(question)), 0);
        }
    }

    private record Retrieval(String embeddingModel, List<Evidence> evidence, RuleResult rule) {
    }

    private record Step(Map<String, Object> values, String outcome) {
    }
}
