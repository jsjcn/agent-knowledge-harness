package cn.knowledgeharness.evaluation;

import java.util.ArrayList;
import java.util.Objects;

import static cn.knowledgeharness.evaluation.RegressionStore.*;

public final class RegressionWorker {

    @FunctionalInterface
    public interface QaRunner {
        Observation ask(Job job);
    }

    private final RegressionStore store;
    private final QaRunner runner;

    public RegressionWorker(RegressionStore store, QaRunner runner) {
        this.store = store;
        this.runner = runner;
    }

    public void runNext() {
        store.claim().ifPresent(this::run);
    }

    private void run(Job job) {
        Observation actual;
        try {
            actual = runner.ask(job);
        } catch (RuntimeException failure) {
            store.retry(job, "QA_EXECUTION_FAILED");
            return;
        }
        if ("UNAVAILABLE".equals(actual.status())) {
            store.retry(job, "QA_UNAVAILABLE");
            return;
        }
        var definition = job.definition();
        if (!job.expectAbsent() && !definition.requiredClaims().isEmpty()
                && definition.expectedStatus().equals(actual.status()) && actual.missingClaims() == null) {
            store.retry(job, "CLAIM_JUDGE_UNAVAILABLE");
            return;
        }
        var failures = new ArrayList<String>();
        boolean cited = actual.citedVersionIds().contains(job.expectedVersionId());
        if (job.expectAbsent()) {
            if (cited) {
                failures.add("ARCHIVED_VERSION_CITED");
            }
        } else {
            if (!definition.expectedStatus().equals(actual.status())) {
                failures.add("ANSWER_STATUS");
            }
            if (("ANSWERED".equals(definition.expectedStatus()) || "PARTIAL".equals(definition.expectedStatus())) && !cited) {
                failures.add("SOURCE_VERSION");
            }
            if (definition.expectedAmount() != null && (actual.amount() == null
                    || definition.expectedAmount().compareTo(actual.amount()) != 0
                    || !Objects.equals(definition.expectedUnit(), actual.unit()))) {
                failures.add("RULE_VALUE");
            }
            if (actual.missingClaims() != null && !actual.missingClaims().isEmpty()) {
                failures.add("REQUIRED_CLAIMS");
            }
        }
        store.finish(job, new Result(actual, failures, null));
    }
}
