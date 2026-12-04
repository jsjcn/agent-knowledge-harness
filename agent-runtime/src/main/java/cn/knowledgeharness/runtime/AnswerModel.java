package cn.knowledgeharness.runtime;

import java.time.OffsetDateTime;
import java.util.List;
import cn.knowledgeharness.retrieval.SearchModel.RuleOption;

public interface AnswerModel {

    String modelId();

    RequestPlan classify(String question, Scope scope);

    default RequestPlan plan(String question, Scope scope, List<Scope> visibleProjects) {
        return classify(question, scope);
    }

    default String selectRule(String question, Scope scope, List<RuleOption> options) {
        return null;
    }

    default String scopeQuestion(String question, Scope scope) {
        return null;
    }

    default List<Integer> missingClaims(List<String> claims, List<String> expectations) {
        return null;
    }

    Draft select(String question, Scope scope, OffsetDateTime asOf, List<SourceExcerpt> excerpts, Intent intent, boolean repair);

    /** Two source numbers for a conflict, an empty list for checked compatibility, null if undetermined. */
    default List<Integer> conflictingPolicies(String question, Scope scope, OffsetDateTime asOf,
                                              List<SourceExcerpt> policies) {
        return null;
    }

    default DurationInputs durationInputs(String question, Scope scope, List<SourceExcerpt> sources) {
        return null;
    }

    record SourceValue(int source, String value) {}
    record MinuteLimit(int source, int minutes) {}
    record DurationInputs(SourceValue start, SourceValue end, MinuteLimit limit) {}

    Presentation present(String question, Scope scope, OffsetDateTime asOf, Intent intent,
                         List<SourceExcerpt> selected, boolean repair);

    default Presentation presentConflict(String question, Scope scope, List<SourceExcerpt> selected, boolean repair) {
        return null;
    }

    boolean supports(String question, Intent intent, List<SourceExcerpt> selected, Presentation presentation);

    boolean supportsConflict(String question, List<SourceExcerpt> selected, Presentation presentation);

    enum Intent { KNOWLEDGE, CONVERSATION, PROJECT_OVERVIEW, PROJECT_PROGRESS, RULE }

    enum TimeUse { EFFECTIVE, EVENT }

    record RequestPlan(Intent intent, String query, List<ProjectTarget> targets, boolean unresolvedProject,
                       boolean comparison, TimeUse timeUse, String dateText) {
        public RequestPlan(Intent intent, String query) {
            this(intent, query, List.of(), false, false, null, null);
        }
    }

    record ProjectTarget(String projectKey, String mention, String question) {}

    record Scope(String key, String name) {
    }

    record SourceExcerpt(int id, String title, String scope, String authority, String role,
                         OffsetDateTime effectiveFrom, OffsetDateTime effectiveTo, String text) {
    }

    record Draft(String status, List<Integer> evidence, List<String> searchQueries) {
        public Draft(String status, List<Integer> evidence) {
            this(status, evidence, List.of());
        }
    }

    record Presentation(List<Statement> statements) {
    }

    record Statement(String text, List<Integer> sources) {
    }
}
