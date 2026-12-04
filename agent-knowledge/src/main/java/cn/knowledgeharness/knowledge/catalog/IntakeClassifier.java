package cn.knowledgeharness.knowledge.catalog;

import java.util.List;

import static cn.knowledgeharness.knowledge.catalog.IntakeStore.Suggestion;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SpaceView;

public interface IntakeClassifier {
    record Excerpt(int number, String section, String text) {}

    Suggestion suggest(String title, List<Excerpt> excerpts, List<SpaceView> candidates);
}
