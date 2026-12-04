package cn.knowledgeharness.runtime;

import cn.knowledgeharness.retrieval.KnowledgeSearch;
import java.time.OffsetDateTime;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static cn.knowledgeharness.retrieval.SearchModel.Snapshot;
import static cn.knowledgeharness.runtime.AgentModel.ProjectOption;
import static cn.knowledgeharness.runtime.AnswerModel.*;

/** Converts untrusted model suggestions to a bounded scope, time and tool selection. */
final class QuestionPlanner {
    private static final Pattern IDENTIFIER = Pattern.compile(
            "(?<![A-Z0-9_-])[A-Z][A-Z0-9]{0,23}[-_][A-Z0-9]+(?:[-_][A-Z0-9]+)*(?![A-Z0-9_-])");
    private final AnswerModel model;
    private final KnowledgeSearch search;

    QuestionPlanner(AnswerModel model, KnowledgeSearch search) {
        this.model = model;
        this.search = search;
    }

    record Plan(Intent intent, String query, List<String> targets, boolean needsScope,
                OffsetDateTime effectiveAt, OffsetDateTime eventDate, String ruleKey, Map<String, String> branchQuestions) {}

    Plan plan(String subject, String question, String currentQuestion, Scope scope, List<ProjectOption> options, boolean scopeExplicit,
              boolean scopeNeeded, OffsetDateTime requestedTime, String explicitRule, Snapshot snapshot) {
        var candidates = options.stream().limit(50).map(option -> new Scope(option.projectKey(), option.displayName())).toList();
        var suggestion = request(question, scope, candidates);
        Intent intent = suggestion == null || suggestion.intent() == null ? Intent.KNOWLEDGE : suggestion.intent();
        if (explicitRule != null) intent = Intent.RULE;
        var suggestedTargets = suggestion == null || suggestion.targets() == null ? List.<ProjectTarget>of() : suggestion.targets();
        var named = namedScopes(currentQuestion, candidates);
        var configured = configuredScopes(currentQuestion, options);
        var modelMatches = suggestedTargets.stream().filter(target -> matchesMention(target, currentQuestion, candidates))
                .map(ProjectTarget::projectKey).distinct().toList();
        var matches = configured.isEmpty() ? modelMatches.isEmpty() ? named : modelMatches : configured;
        boolean unresolved = suggestion != null && suggestion.unresolvedProject() && matches.isEmpty();
        boolean comparison = suggestion != null && suggestion.comparison();

        List<String> targets = List.of();
        if (configured.isEmpty() && named.size() > matches.size()) matches = named;
        boolean canCompare = (!scopeExplicit || scope.key() == null) && comparison && matches.size() >= 2 && matches.size() <= 3;
        if (!unresolved && (canCompare || (!scopeExplicit && !comparison && matches.size() == 1))) {
            targets = matches;
        }
        boolean needsScope = !scopeExplicit && targets.isEmpty()
                && (scopeNeeded || unresolved || comparison || matches.size() > 1);
        var timeUse = suggestion == null ? null : suggestion.timeUse();
        var date = suggestion == null ? null : SourceDates.explicitDate(suggestion.dateText(), currentQuestion);
        if (timeUse != null || intent == Intent.RULE) {
            var exact = SourceDates.singleExactDate(currentQuestion);
            if (exact != null) date = exact;
        }
        OffsetDateTime effective = requestedTime == null && (timeUse == TimeUse.EFFECTIVE
                || (timeUse == null && intent == Intent.RULE)) ? date : null;
        OffsetDateTime eventDate = timeUse == TimeUse.EVENT ? date : null;
        String query = suggestion == null ? null : suggestion.query();
        if (intent == Intent.PROJECT_PROGRESS && SourceDates.mentionsDate(currentQuestion)) {
            intent = Intent.KNOWLEDGE;
            query = null;
        }
        if ((intent != Intent.PROJECT_OVERVIEW && intent != Intent.PROJECT_PROGRESS) || query == null || query.isBlank()
                || query.length() > 500 || query.indexOf('\0') >= 0) query = null;

        String rule = explicitRule;
        if (rule == null && intent == Intent.RULE && !needsScope && targets.size() < 2) {
            String project = targets.isEmpty() ? scope.key() : targets.getFirst();
            String key = "GLOBAL".equals(project) ? null : project;
            var ruleScope = Objects.equals(key, scope.key()) ? scope : new Scope(key, candidates.stream()
                    .filter(candidate -> candidate.key().equals(key)).map(Scope::name).findFirst().orElse(null));
            rule = registeredRule(subject, question, ruleScope, effective == null ? snapshot : new Snapshot(snapshot.revision(), effective));
        }
        var branchQuestions = new HashMap<String, String>();
        if (targets.size() > 1) {
            for (var branch : suggestedTargets) {
                if (branch != null && targets.contains(branch.projectKey()) && validQuestion(branch.question())) {
                    branchQuestions.putIfAbsent(branch.projectKey(), branch.question().strip());
                }
            }
            for (String key : targets) {
                if (branchQuestions.containsKey(key)) continue;
                var branchScope = options.stream().filter(candidate -> key.equals(candidate.projectKey()))
                        .map(candidate -> new Scope(candidate.projectKey(), candidate.displayName())).findFirst().orElseThrow();
                String rewritten;
                try {
                    rewritten = model.scopeQuestion(question, branchScope);
                } catch (RuntimeException unavailable) {
                    rewritten = null;
                }
                if (validQuestion(rewritten)) branchQuestions.put(key, rewritten.strip());
            }
        }
        return new Plan(intent, query, targets, needsScope, effective, eventDate, rule, Map.copyOf(branchQuestions));
    }

    static boolean hasScopeClue(String question, List<ProjectOption> options) {
        return !configuredScopes(question, options).isEmpty()
                || !namedScopes(question, options.stream()
                        .map(option -> new Scope(option.projectKey(), option.displayName())).toList()).isEmpty();
    }

    private static List<String> configuredScopes(String question, List<ProjectOption> options) {
        String mentions = normalize(question);
        var aliases = options.stream().filter(option -> option.routing().aliases().stream()
                .map(QuestionPlanner::normalize).anyMatch(alias -> alias.length() >= 2 && mentions.contains(alias)))
                .map(ProjectOption::projectKey).toList();
        if (!aliases.isEmpty()) return aliases;

        var ids = identifiers(question);
        if (ids.isEmpty()) return List.of();
        return options.stream().filter(option -> ids.stream().anyMatch(id -> belongsTo(option, id)))
                .map(ProjectOption::projectKey).toList();
    }

    static List<String> identifiers(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
        return IDENTIFIER.matcher(normalized).results().map(MatchResult::group).distinct().toList();
    }

    static boolean belongsTo(ProjectOption option, String id) {
        return option.routing().identifiers().contains(id)
                || option.routing().identifierPrefixes().stream().anyMatch(id::startsWith);
    }

    private static List<String> namedScopes(String question, List<Scope> scopes) {
        String text = normalize(question);
        var labels = scopes.stream().map(scope -> normalize(scope.name())).toList();
        return java.util.stream.IntStream.range(0, scopes.size()).filter(index -> {
            String key = normalize(scopes.get(index).key());
            String name = labels.get(index);
            if (key.length() >= 4 && text.contains(key)) return true;
            for (int start = 0; start + 4 <= name.length(); start++) {
                String span = name.substring(start, start + 4);
                if (span.codePoints().allMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)
                        && text.contains(span) && labels.stream().filter(label -> label.contains(span)).count() == 1) return true;
            }
            return name.length() >= 3 && text.contains(name);
        }).mapToObj(index -> scopes.get(index).key()).toList();
    }

    private static boolean matchesMention(ProjectTarget target, String question, List<Scope> scopes) {
        if (target == null || target.mention() == null || !question.contains(target.mention())) return false;
        String mention = normalize(target.mention());
        if (mention.length() < 2) return false;
        var matches = scopes.stream().filter(scope -> normalize(scope.name()).contains(mention)
                || normalize(scope.key()).equals(mention)).toList();
        return matches.size() == 1 && matches.getFirst().key().equals(target.projectKey());
    }

    private static String normalize(String text) {
        return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static boolean validQuestion(String question) {
        return question != null && !question.isBlank() && question.length() <= 500 && question.indexOf('\0') < 0;
    }

    private RequestPlan request(String question, Scope scope, List<Scope> candidates) {
        if (model.modelId() == null) return null;
        try {
            return model.plan(question, scope, candidates);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private String registeredRule(String subject, String question, Scope scope, Snapshot snapshot) {
        var rules = search.ruleOptions(subject, scope.key(), snapshot);
        if (rules == null || rules.isEmpty()) return null;
        String selected;
        try {
            selected = model.selectRule(question, scope, rules);
        } catch (RuntimeException unavailable) {
            return null;
        }
        return rules.stream().map(option -> option.ruleKey()).filter(key -> key.equals(selected)).findFirst().orElse(null);
    }
}
