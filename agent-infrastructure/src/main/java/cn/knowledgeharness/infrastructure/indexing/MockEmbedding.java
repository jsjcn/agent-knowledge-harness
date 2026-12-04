package cn.knowledgeharness.infrastructure.indexing;

import cn.knowledgeharness.knowledge.indexing.EmbeddingPort;
import cn.knowledgeharness.knowledge.indexing.SearchTerms;
import java.util.List;

final class MockEmbedding implements EmbeddingPort {

    private final SearchTerms searchTerms;

    MockEmbedding(SearchTerms searchTerms) {
        this.searchTerms = searchTerms;
    }

    @Override
    public String modelKey() {
        return "mock:icu-hash-v1:1024";
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        return texts.stream().map(this::embedText).toList();
    }

    private float[] embedText(String text) {
        float[] embedding = new float[DIMENSIONS];
        var terms = searchTerms.tokenize(text);
        for (String term : terms) {
            embedding[Math.floorMod(term.hashCode(), DIMENSIONS - 1)]++;
        }
        if (terms.isEmpty()) {
            embedding[DIMENSIONS - 1] = 1;
        }
        return embedding;
    }
}
