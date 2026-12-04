package cn.knowledgeharness.runtime;

import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static cn.knowledgeharness.runtime.AnswerModel.*;

final class GroundedPresentation {

    private static final Pattern NUMBER = Pattern.compile("[0-9]+");
    private final AnswerModel model;

    GroundedPresentation(AnswerModel model) {
        this.model = model;
    }

    Optional<List<Statement>> summarize(String question, Scope scope, OffsetDateTime asOf, Intent intent,
                                        List<SourceExcerpt> sources) {
        try {
            var draft = model.present(question, scope, asOf, intent, sources, false);
            if (supported(question, intent, sources, draft)) return Optional.of(draft.statements());

            var revised = model.present(question, scope, asOf, intent, sources, true);
            if (supported(question, intent, sources, revised)) return Optional.of(revised.statements());
        } catch (RuntimeException unavailable) {
            // The workflow can still provide links to authorized evidence.
        }
        return Optional.empty();
    }

    private boolean supported(String question, Intent intent, List<SourceExcerpt> sources, Presentation draft) {
        return valid(draft, sources) && model.supports(question, intent, sources, draft);
    }

    Optional<List<Statement>> summarizeConflict(String question, Scope scope, List<SourceExcerpt> sources) {
        try {
            var draft = model.presentConflict(question, scope, sources, false);
            if (conflictSupported(question, sources, draft)) return Optional.of(draft.statements());

            var revised = model.presentConflict(question, scope, sources, true);
            if (conflictSupported(question, sources, revised)) return Optional.of(revised.statements());
        } catch (RuntimeException unavailable) {
            // The references stay available even when a short comparison cannot be verified.
        }
        return Optional.empty();
    }

    private boolean conflictSupported(String question, List<SourceExcerpt> sources, Presentation draft) {
        if (!valid(draft, sources) || draft.statements().size() != sources.size()) return false;
        var cited = new HashSet<Integer>();
        for (var claim : draft.statements()) {
            if (claim.text().length() > 100 || claim.sources().size() != 1
                    || !cited.add(claim.sources().getFirst())) return false;
        }
        return model.supportsConflict(question, sources, draft);
    }

    private static boolean valid(Presentation presentation, List<SourceExcerpt> sources) {
        if (presentation == null || presentation.statements() == null || presentation.statements().isEmpty()
                || presentation.statements().size() > 3) {
            return false;
        }
        for (var statement : presentation.statements()) {
            if (statement == null || statement.text() == null || statement.text().isBlank() || statement.text().length() > 260
                    || statement.text().lines().count() != 1 || statement.sources() == null || statement.sources().isEmpty() || statement.sources().size() > sources.size()
                    || statement.sources().stream().anyMatch(id -> id == null || id < 1 || id > sources.size())) {
                return false;
            }
            var numbers = new HashSet<String>();
            for (int id : statement.sources()) {
                var source = sources.get(id - 1);
                NUMBER.matcher(source.title() + " " + source.text()).results().forEach(match -> numbers.add(match.group()));
            }
            if (NUMBER.matcher(statement.text()).results().anyMatch(match -> !numbers.contains(match.group()))) {
                return false;
            }
        }
        return true;
    }
}
