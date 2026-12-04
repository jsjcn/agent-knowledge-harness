package cn.knowledgeharness;

import cn.knowledgeharness.evaluation.RegressionStore;
import cn.knowledgeharness.evaluation.RegressionWorker;
import cn.knowledgeharness.runtime.AgentModel.Citation;
import cn.knowledgeharness.runtime.AgentModel.Claim;
import cn.knowledgeharness.runtime.AgentModel.Question;
import cn.knowledgeharness.runtime.AgentWorkflow;
import cn.knowledgeharness.runtime.AnswerModel;
import java.util.Objects;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
class EvaluationConfiguration {

    @Bean
    ScheduledRegressions scheduledRegressions(RegressionStore store, AgentWorkflow workflow, AnswerModel model) {
        return new ScheduledRegressions(new RegressionWorker(store, job -> {
            var input = job.definition();
            var answer = workflow.evaluate(job.subject(), new Question(input.question(),
                    Objects.requireNonNullElse(job.projectKey(), "GLOBAL"), job.asOf(), input.ruleKey()), job.snapshotRevision());
            var fact = answer.ruleFact();
            var missing = !job.expectAbsent() && !input.requiredClaims().isEmpty() && input.expectedStatus().equals(answer.status().name())
                    ? model.missingClaims(answer.claims().stream().map(Claim::text).toList(), input.requiredClaims()) : null;
            return new RegressionStore.Observation(answer.status().name(),
                    answer.citations().stream().map(Citation::versionId).distinct().toList(),
                    fact == null ? null : fact.amount(), fact == null ? null : fact.unit(),
                    answer.chatModel(), answer.embeddingModel(), missing);
        }));
    }

    record ScheduledRegressions(RegressionWorker worker) {
        @Scheduled(fixedDelayString = "${harness.evaluation.poll-delay-ms:750}")
        public void run() {
            worker.runNext();
        }
    }
}
