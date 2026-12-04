package cn.knowledgeharness.web;

import cn.knowledgeharness.evaluation.RegressionStore;
import jakarta.validation.constraints.Min;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

import static cn.knowledgeharness.evaluation.RegressionStore.*;

@RestController
@RequestMapping("/api/evaluation")
class EvaluationController {

    private final RegressionStore store;

    EvaluationController(RegressionStore store) {
        this.store = store;
    }

    @PostMapping("/cases")
    CaseView register(Principal actor, @RequestBody CaseInput input) {
        return store.register(actor.getName(), input);
    }

    @GetMapping("/regressions")
    List<Run> runs(Principal actor, @RequestParam(required = false) String projectKey,
                   @RequestParam(required = false) @Min(1) Long publicationRevision) {
        return store.runs(actor.getName(), KnowledgeController.project(projectKey), publicationRevision);
    }
}
