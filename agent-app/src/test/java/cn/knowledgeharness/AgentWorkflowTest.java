package cn.knowledgeharness;

import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.Anchor;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.RoutingHints;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SourceMetadata;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SourceRole;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SpaceView;
import cn.knowledgeharness.retrieval.KnowledgeSearch;
import cn.knowledgeharness.runtime.AgentRunLog;
import cn.knowledgeharness.runtime.AgentCheckpoints;
import cn.knowledgeharness.runtime.AgentConversations;
import cn.knowledgeharness.runtime.AgentWorkflow;
import cn.knowledgeharness.runtime.AnswerModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static cn.knowledgeharness.retrieval.SearchModel.*;
import static cn.knowledgeharness.runtime.AgentModel.*;
import static cn.knowledgeharness.runtime.AnswerModel.Intent.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentWorkflowTest {

    private final KnowledgeCatalog catalog = mock(KnowledgeCatalog.class);
    private final KnowledgeSearch search = mock(KnowledgeSearch.class);
    private final AnswerModel model = mock(AnswerModel.class);
    private final AgentRunLog log = mock(AgentRunLog.class);
    private final AgentCheckpoints checkpoints = mock(AgentCheckpoints.class);
    private final Snapshot snapshot = new Snapshot(7, OffsetDateTime.parse("2026-11-28T12:00:00+08:00"));
    private AgentWorkflow workflow;

    @BeforeEach
    void createGraph() throws Exception {
        workflow = new AgentWorkflow(catalog, search, model, log, checkpoints, new ObjectMapper().findAndRegisterModules());
        when(model.modelId()).thenReturn("test-model");
        when(model.plan(anyString(), any(), anyList())).thenAnswer(call -> model.classify(call.getArgument(0), call.getArgument(1)));
        when(model.present(anyString(), any(), any(), any(), anyList(), eq(false))).thenAnswer(call -> {
            List<AnswerModel.SourceExcerpt> sources = call.getArgument(4);
            return sources.isEmpty() ? null : new AnswerModel.Presentation(List.of(
                    new AnswerModel.Statement(sources.getFirst().text(), List.of(1))));
        });
        when(model.supports(anyString(), any(), anyList(), any())).thenReturn(true);
    }

    @Test
    void eachInvocationUsesItsOwnActorAndEvidence() {
        var a = provideEvidence("reader-a", "A", "每次添加链接任务提供两个候选项供编辑者核对。");
        var b = provideEvidence("reader-b", "B", "添加图片任务需要编辑者复核后撰写图注。");
        when(model.select(anyString(), any(AnswerModel.Scope.class), eq(snapshot.asOf()), anyList(), eq(AnswerModel.Intent.KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));

        var first = workflow.ask("reader-a", new Question("如何核对链接？", "A", null, null));
        var second = workflow.ask("reader-b", new Question("添加图片需要什么？", "B", null, null));

        assertThat(second.taskId()).isNotEqualTo(first.taskId());
        assertThat(first.citations()).extracting(Citation::evidenceId).containsExactly(a.evidenceId());
        assertThat(second.citations()).extracting(Citation::evidenceId).containsExactly(b.evidenceId());
        assertThat(second.answer()).isEqualTo(b.content());
    }

    @Test
    void rejectsInventedCitationIdsAfterOneRepair() {
        provideEvidence("reader-a", "A", "每次添加链接任务提供两个候选项供编辑者核对。");
        when(model.select(anyString(), eq(new AnswerModel.Scope("A", "A")), eq(snapshot.asOf()), anyList(), any(AnswerModel.Intent.class), anyBoolean()))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(99)));

        var answer = workflow.ask("reader-a", new Question("如何核对链接？", "A", null, null));

        assertThat(answer.status()).isEqualTo(Status.INSUFFICIENT);
        assertThat(answer.citations()).isEmpty();
        verify(model, times(1)).select(anyString(), eq(new AnswerModel.Scope("A", "A")), eq(snapshot.asOf()), anyList(), eq(AnswerModel.Intent.KNOWLEDGE), eq(true));
        verify(log).step(answer.taskId(), 0, "repair_draft", "INVALID_CITATION", 0);
    }

    @Test
    void preventsCitingEvidenceArchivedDuringGeneration() {
        var evidence = provideEvidence("reader-a", "A", "每次添加链接任务提供两个候选项供编辑者核对。");
        when(model.select(anyString(), eq(new AnswerModel.Scope("A", "A")), eq(snapshot.asOf()), anyList(), eq(AnswerModel.Intent.KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));
        when(search.revalidate("reader-a", "A", snapshot.asOf(), Set.of(evidence.evidenceId()))).thenReturn(List.of());

        var answer = workflow.ask("reader-a", new Question("如何核对链接？", "A", null, null));

        assertThat(answer.status()).isEqualTo(Status.INSUFFICIENT);
        assertThat(answer.claims()).isEmpty();
        assertThat(answer.citations()).isEmpty();
    }

    @Test
    void reportsAmbiguousScopeWithoutRetrievingAcrossProjects() {
        when(catalog.visibleSpaces("owner")).thenReturn(List.of(
                new SpaceView(UUID.randomUUID(), "PROJECT", "A", "添加链接", true, true),
                new SpaceView(UUID.randomUUID(), "PROJECT", "B", "添加图片", true, true)));
        when(search.snapshot("owner", null, null)).thenReturn(snapshot);

        var answer = workflow.ask("owner", new Question("每次任务提供几项建议？", null, null, null));

        assertThat(answer.status()).isEqualTo(Status.WAITING_CLARIFICATION);
        assertThat(answer.followUpId()).isNotNull();
        assertThat(answer.options()).extracting(ProjectOption::projectKey).containsExactly("A", "B");
        verify(search, never()).search(anyString(), any(), anyString(), any(), anyInt(), any(Snapshot.class));
        verify(model, never()).select(anyString(), any(AnswerModel.Scope.class), any(OffsetDateTime.class), anyList(), any(AnswerModel.Intent.class), anyBoolean());
    }

    @Test
    void resolvesConfiguredAliasesAndPrefixesWithoutModelRouting() {
        var project = new SpaceView(UUID.randomUUID(), "PROJECT", "returns", "售后服务空间", false, false,
                new RoutingHints(List.of("返货"), List.of("RET-"), List.of("AB-01")));
        var other = new SpaceView(UUID.randomUUID(), "PROJECT", "warehouse", "仓内运营", false, false,
                new RoutingHints(List.of("仓储"), List.of("WH-"), List.of("AB-01")));
        when(catalog.visibleSpaces("viewer")).thenReturn(List.of(project, other));
        when(search.snapshot("viewer", null, null)).thenReturn(snapshot);
        provideEvidence("viewer", "returns", "RET-842 退货登记需保留原始商品图片。");
        when(model.select(anyString(), any(), eq(snapshot.asOf()), anyList(), eq(KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));

        for (String question : List.of("返货怎么登记？", "请问 ret-842 怎么登记？")) {
            var answer = workflow.ask("viewer", new Question(question, null, null, null));
            assertThat(answer.status()).isEqualTo(Status.ANSWERED);
            assertThat(answer.projectKey()).isEqualTo("returns");
        }
        var ambiguous = workflow.ask("viewer", new Question("AB-01 目前怎么处理？", null, null, null));
        assertThat(ambiguous.status()).isEqualTo(Status.WAITING_CLARIFICATION);
        assertThat(ambiguous.options()).extracting(ProjectOption::projectKey).containsExactly("returns", "warehouse");
        verify(search, never()).search(eq("viewer"), eq("warehouse"), anyString(), any(), anyInt(), any(Snapshot.class));
    }

    @Test
    void reportsMissingIdentifierEvenWhenRelatedHandbookIsSearchable() {
        String question = "RET-842 是谁签收的？";
        when(catalog.visibleSpaces("viewer")).thenReturn(List.of(
                new SpaceView(UUID.randomUUID(), "PROJECT", "returns", "售后服务空间", false, false,
                        new RoutingHints(List.of("返货"), List.of("RET-"), List.of()))));
        provideEvidence("viewer", "returns", "值班人员应在 15 分钟内签收退货。");

        var result = workflow.ask("viewer", new Question(question, null, null, null));
        assertThat(result.status()).isEqualTo(Status.INSUFFICIENT);
        assertThat(result.answer()).contains("RET-842", "未找到", "原始记录");
        assertThat(result.citations()).isEmpty();
        verify(model, never()).select(anyString(), any(), any(), anyList(), any(), anyBoolean());
    }

    @Test
    void computesElapsedMinutesFromTwoCitedRecordFields() {
        String question = "RET-842 隔了几分钟才签收，算超时吗？";
        var scope = new AnswerModel.Scope("returns", "售后服务空间");
        when(catalog.visibleSpaces("viewer")).thenReturn(List.of(new SpaceView(UUID.randomUUID(), "PROJECT",
                "returns", scope.name(), false, false, new RoutingHints(List.of(), List.of("RET-"), List.of()))));
        var record = provideEvidence("viewer", "returns",
                "RET-842 开始 2026-11-28 08:31:00。余禾签收 2026-11-28 08:42:00。");
        var limit = policy("值班手册", "在 15 分钟内（含）签收。");
        when(search.search("viewer", "returns", question, Mode.HYBRID, 30, snapshot)).thenReturn(
                new SearchResult(snapshot.revision(), snapshot.asOf(), Mode.HYBRID, "test-embedding",
                        List.of(new SearchHit(record, 1), new SearchHit(limit, .9))));
        when(model.select(eq(question), eq(scope), eq(snapshot.asOf()), anyList(), eq(KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));
        when(search.revalidate("viewer", "returns", snapshot.asOf(), Set.of(record.evidenceId(), limit.evidenceId())))
                .thenReturn(List.of(record, limit));

        var answer = workflow.ask("viewer", new Question(question, null, null, null));
        assertThat(answer.answer()).contains("11 分钟", "15 分钟，未超时");
        assertThat(answer.citations()).extracting(Citation::evidenceId).containsExactly(record.evidenceId(), limit.evidenceId());
        verify(model, never()).durationInputs(anyString(), any(), anyList());
    }

    @Test
    void checksParallelOfficialReleasesBeforeReturningOneAsTheRule() {
        var first = policy("售后处理单 A", "返货未签收 5 分钟后通知值班负责人。");
        var second = policy("售后处理单 B", "返货未签收 8 分钟后通知值班负责人。", snapshot.asOf().minusDays(1), null);
        var scope = new AnswerModel.Scope("returns", "returns");
        var question = preparePolicyQuestion(List.of(first, second));
        when(model.conflictingPolicies(eq(question), eq(scope), eq(snapshot.asOf()), anyList())).thenReturn(List.of(1, 2));

        var summary = new AnswerModel.Presentation(List.of(
                new AnswerModel.Statement("第一份要求 5 分钟后通知。", List.of(1)),
                new AnswerModel.Statement("第二份要求 8 分钟后通知。", List.of(2))));
        var incomplete = new AnswerModel.Presentation(List.of(
                new AnswerModel.Statement("应该按 5 分钟执行。", List.of(1))));
        when(model.presentConflict(eq(question), eq(scope), anyList(), anyBoolean())).thenReturn(summary, incomplete);
        when(model.supportsConflict(eq(question), anyList(), eq(summary))).thenReturn(true);

        var answer = workflow.ask("viewer", new Question(question, "returns", null, null));
        assertThat(answer.status()).isEqualTo(Status.WAITING_CONFIRMATION);
        assertThat(answer.answer()).contains("冲突", "第一份要求 5 分钟后通知。", "第二份要求 8 分钟后通知。")
                .doesNotContain(first.content(), second.content());
        assertThat(answer.citations()).extracting(Citation::evidenceId).containsExactly(first.evidenceId(), second.evidenceId());
        assertThat(answer.citations()).extracting(Citation::excerpt).containsExactly(first.content(), second.content());

        var fallback = workflow.ask("viewer", new Question(question, "returns", null, null));
        assertThat(fallback.status()).isEqualTo(Status.WAITING_CONFIRMATION);
        assertThat(fallback.answer()).contains("查看《售后处理单 A》", "查看《售后处理单 B》")
                .doesNotContain("按 5 分钟执行", first.content(), second.content());
    }

    @Test
    void withholdsUnverifiedPolicyValuesAndLetsCheckedCompatibleDocumentsAnswer() {
        var first = policy("售后处理单 A", "返货未签收 5 分钟后通知值班负责人。");
        var second = policy("售后处理单 B", "换货未签收 8 分钟后通知值班负责人。");
        var question = new Question(preparePolicyQuestion(List.of(first, second)), "returns", null, null);
        when(model.conflictingPolicies(anyString(), any(), any(), anyList()))
                .thenThrow(new IllegalStateException("model timeout"))
                .thenReturn(null).thenReturn(List.of(1, 99)).thenReturn(List.of());

        for (int attempt = 0; attempt < 3; attempt++) {
            var answer = workflow.ask("viewer", question);
            assertThat(answer.status()).isEqualTo(Status.WAITING_CONFIRMATION);
            assertThat(answer.followUpId()).isNotNull();
            assertThat(answer.claims()).isEmpty();
            assertThat(answer.answer()).contains("还没核清").doesNotContain("冲突", "5 分钟", "8 分钟");
            assertThat(answer.citations()).extracting(Citation::evidenceId).containsExactly(first.evidenceId(), second.evidenceId());
            verify(log).step(answer.taskId(), 0, "policy_conflict_check", "UNVERIFIED", 0);
        }
        var checked = workflow.ask("viewer", question);
        assertThat(checked.status()).isEqualTo(Status.ANSWERED);
        assertThat(checked.answer()).contains("5 分钟");
    }

    @Test
    void excludesThePreviousAndFuturePolicyAtTheReleaseBoundary() {
        var current = policy("当前规定", "未签收 5 分钟后通知。");
        var expired = policy("旧规定", "未签收 8 分钟后通知。", snapshot.asOf().minusDays(1), snapshot.asOf());
        var future = policy("待生效规定", "未签收 9 分钟后通知。", snapshot.asOf().plusMinutes(1), null);
        var question = preparePolicyQuestion(List.of(current, expired, future));
        var answer = workflow.ask("viewer", new Question(question, "returns", null, null));
        assertThat(answer.status()).isEqualTo(Status.ANSWERED);
        assertThat(answer.citations()).extracting(Citation::evidenceId).containsExactly(current.evidenceId());
        verify(model, never()).conflictingPolicies(anyString(), any(), any(), anyList());
    }

    @Test
    void escalatesWhenNotAllRetrievedPoliciesFitInOneReview() {
        var policies = java.util.stream.IntStream.range(0, 7).mapToObj(i -> policy("售后规则 " + i, "未签收后通知。")).toList();
        var question = preparePolicyQuestion(policies);
        when(model.conflictingPolicies(anyString(), any(), any(), anyList())).thenReturn(List.of());
        var answer = workflow.ask("viewer", new Question(question, "returns", null, null));
        assertThat(answer.status()).isEqualTo(Status.WAITING_CONFIRMATION);
        assertThat(answer.claims()).isEmpty();
        assertThat(answer.followUpId()).isNotNull();
    }

    private String preparePolicyQuestion(List<Evidence> policies) {
        var question = "返货未签收多久通知负责人？";
        var scope = new AnswerModel.Scope("returns", "returns");
        when(search.snapshot("viewer", "returns", null)).thenReturn(snapshot);
        when(search.search("viewer", "returns", question, Mode.HYBRID, 30, snapshot)).thenReturn(
                new SearchResult(snapshot.revision(), snapshot.asOf(), Mode.HYBRID, "test-embedding",
                        policies.stream().map(item -> new SearchHit(item, 1)).toList()));
        when(model.classify(question, scope)).thenReturn(new AnswerModel.RequestPlan(RULE, null));
        when(model.select(eq(question), eq(scope), eq(snapshot.asOf()), anyList(), eq(RULE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));
        when(search.revalidate(eq("viewer"), eq("returns"), eq(snapshot.asOf()), anySet())).thenAnswer(call -> {
            Set<UUID> ids = call.getArgument(3);
            return policies.stream().filter(item -> ids.contains(item.evidenceId())).toList();
        });
        return question;
    }

    private Evidence policy(String title, String text) {
        return policy(title, text, snapshot.asOf(), null);
    }

    private Evidence policy(String title, String text, OffsetDateTime from, OffsetDateTime to) {
        return new Evidence(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, UUID.randomUUID(),
                "PROJECT", "returns", title, "policy.md", text, new Anchor(null, "规则", 1, 1, null),
                "OFFICIAL_POLICY", "ACTIVE", from, to, "/api/file", null,
                new SourceMetadata(null, null, SourceRole.RELEASE));
    }

    @Test
    void answersConversationBeforeRequestingScopeOrSearching() {
        String greeting = "下午好，初次使用";
        when(catalog.visibleSpaces("owner")).thenReturn(List.of(
                new SpaceView(UUID.randomUUID(), "PROJECT", "A", "甲", true, true),
                new SpaceView(UUID.randomUUID(), "PROJECT", "B", "乙", true, true)));
        when(search.snapshot("owner", null, null)).thenReturn(snapshot);
        when(model.classify(greeting, new AnswerModel.Scope(null, null))).thenReturn(new AnswerModel.RequestPlan(CONVERSATION, null));

        var result = workflow.ask("owner", new Question(greeting, null, null, null));

        assertThat(result.status()).isEqualTo(Status.GUIDANCE);
        assertThat(result.followUpId()).isNull();
        assertThat(result.citations()).isEmpty();
        verify(search, never()).search(anyString(), any(), anyString(), any(), anyInt(), any(Snapshot.class));
    }

    @Test
    void describesSelectedProjectFromItsOwnEvidenceAndReturnsDirectAnswer() {
        var project = provideEvidence("viewer", "warehouse", "为值班员汇总到货记录，并提示缺货。");
        var team = new Evidence(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, UUID.randomUUID(),
                "GLOBAL", null, "团队目录", "team.md", "仓库与销售属于同一团队。", null,
                "APPROVED_REFERENCE", "ACTIVE", snapshot.asOf(), null, "/api/team", null, null);
        String question = "我们选的这块主要解决什么？";
        String rewritten = "项目用途 服务对象";
        when(model.classify(question, new AnswerModel.Scope("warehouse", "warehouse"))).thenReturn(new AnswerModel.RequestPlan(PROJECT_OVERVIEW, rewritten));
        when(search.search("viewer", "warehouse", rewritten, Mode.HYBRID, 30, snapshot))
                .thenReturn(new SearchResult(snapshot.revision(), snapshot.asOf(), Mode.HYBRID, "test-embedding",
                        List.of(new SearchHit(team, .9), new SearchHit(project, .8))));
        when(model.select(eq(question), eq(new AnswerModel.Scope("warehouse", "warehouse")), eq(snapshot.asOf()), anyList(), eq(PROJECT_OVERVIEW), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));
        String conclusion = "这个项目给值班员提供到货汇总和缺货提醒。";
        when(model.present(eq(question), eq(new AnswerModel.Scope("warehouse", "warehouse")), eq(snapshot.asOf()),
                eq(PROJECT_OVERVIEW), anyList(), eq(false)))
                .thenReturn(new AnswerModel.Presentation(List.of(new AnswerModel.Statement(conclusion, List.of(1)))));
        when(model.supports(eq(question), eq(PROJECT_OVERVIEW), anyList(), any(AnswerModel.Presentation.class))).thenReturn(true);

        var result = workflow.ask("viewer", new Question(question, "warehouse", null, null));

        assertThat(result.answer()).isEqualTo(conclusion);
        assertThat(result.citations()).extracting(Citation::evidenceId).containsExactly(project.evidenceId());
        assertThat(result.claims()).containsExactly(new Claim(conclusion, project.evidenceId()));
    }

    @Test
    void rejectsNumbersThatThePresentationSourcesDoNotContain() {
        var source = provideEvidence("viewer", "warehouse", "验收指南\n每箱核验 4 件货物。\n物料部 · 第 1 页");
        var scope = new AnswerModel.Scope("warehouse", "warehouse");
        when(model.select(anyString(), eq(scope), eq(snapshot.asOf()), anyList(), eq(KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));
        var hallucinated = new AnswerModel.Presentation(List.of(new AnswerModel.Statement("每箱核验 8 件货物。", List.of(1))));
        when(model.present(anyString(), eq(scope), eq(snapshot.asOf()), eq(KNOWLEDGE), anyList(), anyBoolean()))
                .thenReturn(hallucinated);

        var result = workflow.ask("viewer", new Question("每箱验几件？", "warehouse", null, null));

        assertThat(result.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(result.answer()).contains("暂时无法生成", "引用证据").doesNotContain("8 件", "物料部", "每箱核验");
        assertThat(result.claims()).isEmpty();
        assertThat(result.citations()).extracting(Citation::excerpt).containsExactly(source.content());
        assertThat(result.followUpId()).isNull();
        verify(model).present(anyString(), eq(scope), eq(snapshot.asOf()), eq(KNOWLEDGE), anyList(), eq(true));
        verify(model, never()).supports(anyString(), any(), anyList(), eq(hallucinated));
    }

    @Test
    void datedQuestionKeepsItsOriginalQueryEvenIfClassifiedAsRecentProgress() {
        var source = provideEvidence("viewer", "warehouse", "2022 年 5 月完成到货记录导入。");
        String question = "2022 年 5 月做到了什么？";
        var scope = new AnswerModel.Scope("warehouse", "warehouse");
        when(model.classify(question, scope)).thenReturn(new AnswerModel.RequestPlan(PROJECT_PROGRESS, "最近发布"));
        when(model.select(eq(question), eq(scope), eq(snapshot.asOf()), anyList(), eq(KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));

        var result = workflow.ask("viewer", new Question(question, "warehouse", null, null));

        assertThat(result.answer()).isEqualTo(source.content());
        verify(search).search("viewer", "warehouse", question, Mode.HYBRID, 30, snapshot);
    }

    @Test
    void rewritesAnIncompleteSummaryUsingBothExcerpts() {
        var first = provideEvidence("viewer", "warehouse", "甲库每天验收 4 箱。");
        var second = provideEvidence("viewer", "warehouse", "乙库每天验收 8 箱。");
        String question = "两个仓库分别验收多少？";
        var scope = new AnswerModel.Scope("warehouse", "warehouse");
        when(search.search("viewer", "warehouse", question, Mode.HYBRID, 30, snapshot))
                .thenReturn(new SearchResult(snapshot.revision(), snapshot.asOf(), Mode.HYBRID, "test-embedding",
                        List.of(new SearchHit(first, .9), new SearchHit(second, .8))));
        when(search.revalidate("viewer", "warehouse", snapshot.asOf(), Set.of(first.evidenceId(), second.evidenceId())))
                .thenReturn(List.of(first, second));
        when(model.select(eq(question), eq(scope), eq(snapshot.asOf()), anyList(), eq(KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1, 2)));
        var incomplete = new AnswerModel.Presentation(List.of(new AnswerModel.Statement("甲库每天验收 4 箱。", List.of(1))));
        String conclusion = "每天验收的数量分别是甲库 4 箱、乙库 8 箱。";
        var complete = new AnswerModel.Presentation(List.of(new AnswerModel.Statement(conclusion, List.of(1, 2))));
        when(model.present(eq(question), eq(scope), eq(snapshot.asOf()), eq(KNOWLEDGE), anyList(), eq(false)))
                .thenReturn(incomplete);
        when(model.present(eq(question), eq(scope), eq(snapshot.asOf()), eq(KNOWLEDGE), anyList(), eq(true)))
                .thenReturn(complete);
        when(model.supports(eq(question), eq(KNOWLEDGE), anyList(), eq(incomplete))).thenReturn(false);

        var result = workflow.ask("viewer", new Question(question, "warehouse", null, null));

        assertThat(result.answer()).isEqualTo(conclusion);
        assertThat(result.claims().getFirst().evidenceIds()).containsExactly(first.evidenceId(), second.evidenceId());
        assertThat(result.citations()).extracting(Citation::excerpt).containsExactly(first.content(), second.content());
        verify(model).supports(eq(question), eq(KNOWLEDGE), anyList(), eq(complete));
    }

    @Test
    void summarizesProjectProgressWithoutRepeatingTheSourceHeader() {
        var source = provideEvidence("viewer", "warehouse", "仓储周报 · 内部\n6 月 8 日完成到货记录导入。\n编制：供应链组");
        var scope = new AnswerModel.Scope("warehouse", "warehouse");
        String question = "仓储项目最近做到哪一步了？";
        when(model.classify(question, scope)).thenReturn(new AnswerModel.RequestPlan(PROJECT_PROGRESS, "最近进展"));
        when(model.select(eq(question), eq(scope), eq(snapshot.asOf()), anyList(), eq(PROJECT_PROGRESS), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));
        String conclusion = "到货记录已经在 6 月 8 日导入。";
        when(model.present(eq(question), eq(scope), eq(snapshot.asOf()), eq(PROJECT_PROGRESS), anyList(), eq(false)))
                .thenReturn(new AnswerModel.Presentation(List.of(new AnswerModel.Statement(conclusion, List.of(1)))));

        var result = workflow.ask("viewer", new Question(question, "warehouse", null, null));

        assertThat(result.status()).isEqualTo(Status.ANSWERED);
        assertThat(result.answer()).isEqualTo(conclusion);
        assertThat(result.citations()).extracting(Citation::excerpt).containsExactly(source.content());
    }

    @Test
    void answersFromAuthorizedKeywordEvidenceWhenEmbeddingsAreUnavailable() {
        var evidence = provideEvidence("viewer", "warehouse", "每箱核验 4 件货物。");
        String question = "每箱验几件？";
        when(search.search("viewer", "warehouse", question, Mode.HYBRID, 30, snapshot))
                .thenReturn(new SearchResult(snapshot.revision(), snapshot.asOf(), Mode.KEYWORD, null,
                        List.of(new SearchHit(evidence, 1))));
        when(model.select(eq(question), any(), eq(snapshot.asOf()), anyList(), eq(KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));

        var answer = workflow.ask("viewer", new Question(question, "warehouse", null, null));

        assertThat(answer.status()).isEqualTo(Status.ANSWERED);
        assertThat(answer.embeddingModel()).isNull();
        assertThat(answer.answer()).contains("4 件");
        assertThat(answer.citations()).extracting(Citation::evidenceId).containsExactly(evidence.evidenceId());
        verify(log).step(eq(answer.taskId()), eq(0L), eq("retrieve"), eq("KEYWORD_FALLBACK:1"), anyLong());
    }

    @Test
    void expandsWhenTheFirstSearchMissesAndReturnsTheNewEvidence() {
        var evidence = provideEvidence("reader-b", "B", "给无图章节添加图片时，条目的其他章节可以已有图片。");
        String question = "这类任务怎么判断图片适用条件？";
        when(search.search("reader-b", "B", question, Mode.HYBRID, 30, snapshot))
                .thenReturn(new SearchResult(snapshot.revision(), snapshot.asOf(), Mode.HYBRID, "test-embedding", List.of()));
        when(model.select(anyString(), eq(new AnswerModel.Scope("B", "B")), eq(snapshot.asOf()), anyList(), eq(AnswerModel.Intent.KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));

        var answer = workflow.ask("reader-b", new Question(question, "B", null, null));

        assertThat(answer.status()).isEqualTo(Status.ANSWERED);
        assertThat(answer.citations()).extracting(Citation::evidenceId).containsExactly(evidence.evidenceId());
        verify(search).search("reader-b", "B", "B " + question, Mode.HYBRID, 30, snapshot);
    }

    @Test
    void retainsSupportedPartialAnswerAfterTwoUnsuccessfulExpansions() {
        var evidence = provideEvidence("reader-b", "B", "官方帮助允许社区管理员调整功能设置。");
        when(model.select(anyString(), eq(new AnswerModel.Scope("B", "B")), eq(snapshot.asOf()), anyList(), eq(AnswerModel.Intent.KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("PARTIAL", List.of(1), List.of("站点具体配置")))
                .thenReturn(new AnswerModel.Draft("INSUFFICIENT", List.of(), List.of("社区管理记录")));

        var answer = workflow.ask("reader-b", new Question("具体哪个站点启用了哪些设置？", "B", null, null));

        assertThat(answer.status()).isEqualTo(Status.PARTIAL);
        assertThat(answer.citations()).extracting(Citation::evidenceId).containsExactly(evidence.evidenceId());
        assertThat(answer.followUpId()).isNotNull();
        verify(search, times(3)).search(eq("reader-b"), eq("B"), anyString(), eq(Mode.HYBRID), eq(30), eq(snapshot));
    }

    @Test
    void followUpSearchUsesThePriorProjectAndRecordWithTheNewTurnSnapshot() {
        var conversation = UUID.randomUUID();
        when(catalog.visibleSpaces("viewer")).thenReturn(List.of(
                new SpaceView(UUID.randomUUID(), "PROJECT", "warehouse", "仓内运营", false, false),
                new SpaceView(UUID.randomUUID(), "PROJECT", "settlement", "结算工作台", false, false)));
        when(search.snapshot("viewer", null, null)).thenReturn(snapshot);
        var evidence = provideEvidence("viewer", "warehouse", "单据 EVT-17 由余禾签收。");
        when(log.conversationContext(any(), eq("viewer"))).thenReturn(
                new AgentConversations.Context(true, "warehouse", "2026-11-01 的 EVT-17 有什么记录？"));
        when(model.select(anyString(), any(), eq(snapshot.asOf()), anyList(), eq(KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));

        var answer = workflow.ask("viewer", new Question("那谁签收的？", null, null, null, conversation, 1L));

        assertThat(answer.status()).isEqualTo(Status.ANSWERED);
        assertThat(answer.projectKey()).isEqualTo("warehouse");
        assertThat(answer.asOf()).isEqualTo(snapshot.asOf());
        assertThat(answer.citations()).extracting(Citation::evidenceId).containsExactly(evidence.evidenceId());
        verify(log).append(eq(answer.taskId()), eq("viewer"), eq("那谁签收的？"), isNull(), eq(snapshot),
                any(), eq(false), eq(conversation), eq(1L), eq(true));
        verify(search).search("viewer", "warehouse", "那谁签收的？ EVT-17", Mode.HYBRID, 30, snapshot);
    }

    @Test
    void unavailableConversationContextAsksForTheSubjectWithoutSearchingElsewhere() {
        when(search.snapshot("viewer", null, null)).thenReturn(snapshot);
        when(log.conversationContext(any(), eq("viewer"))).thenReturn(new AgentConversations.Context(true, null, null));

        var answer = workflow.ask("viewer", new Question("那用了多久？", null, null, null, UUID.randomUUID(), 1L));

        assertThat(answer.status()).isEqualTo(Status.WAITING_CLARIFICATION);
        assertThat(answer.answer()).contains("请补充项目名、记录编号");
        assertThat(answer.followUpId()).isNotNull();
        verify(search, never()).search(anyString(), any(), anyString(), any(Mode.class), anyInt(), any(Snapshot.class));
    }

    @Test
    void aNewNamedProjectDoesNotCarryOverThePreviousTopic() {
        var conversation = UUID.randomUUID();
        when(catalog.visibleSpaces("viewer")).thenReturn(List.of(
                new SpaceView(UUID.randomUUID(), "PROJECT", "warehouse", "仓内运营", false, false),
                new SpaceView(UUID.randomUUID(), "PROJECT", "settlement", "结算工作台", false, false)));
        when(search.snapshot("viewer", null, null)).thenReturn(snapshot);
        provideEvidence("viewer", "settlement", "结算队列每天检查。");
        when(log.conversationContext(any(), eq("viewer"))).thenReturn(AgentConversations.Context.NONE);
        when(model.select(anyString(), any(), eq(snapshot.asOf()), anyList(), eq(KNOWLEDGE), eq(false)))
                .thenReturn(new AnswerModel.Draft("ANSWERED", List.of(1)));

        var answer = workflow.ask("viewer", new Question("那结算工作台呢？", null, null, null, conversation, 2L));

        assertThat(answer.projectKey()).isEqualTo("settlement");
        verify(log).append(eq(answer.taskId()), eq("viewer"), eq("那结算工作台呢？"), isNull(), eq(snapshot),
                any(), eq(false), eq(conversation), eq(2L), eq(false));
        verify(search).search("viewer", "settlement", "那结算工作台呢？", Mode.HYBRID, 30, snapshot);
    }

    private Evidence provideEvidence(String subject, String project, String text) {
        var evidence = new Evidence(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, UUID.randomUUID(),
                "PROJECT", project, "指南", "guide.md", text, new Anchor(null, "规则", 1, 1, null),
                "APPROVED_REFERENCE", "ACTIVE", snapshot.asOf(), null, "/api/file", null, null);
        when(search.snapshot(subject, project, null)).thenReturn(snapshot);
        when(search.search(eq(subject), eq(project), anyString(), eq(Mode.HYBRID), eq(30), eq(snapshot)))
                .thenReturn(new SearchResult(snapshot.revision(), snapshot.asOf(), Mode.HYBRID, "test-embedding",
                        List.of(new SearchHit(evidence, 1.0))));
        when(search.revalidate(subject, project, snapshot.asOf(), Set.of(evidence.evidenceId())))
                .thenReturn(List.of(evidence));
        return evidence;
    }
}
