package cn.knowledgeharness.knowledge.indexing;

import java.util.List;

public interface EmbeddingPort {

    int DIMENSIONS = 1024;

    String modelKey();

    List<float[]> embed(List<String> texts);

    static float[] requireValid(float[] values) {
        if (values == null || values.length != DIMENSIONS) {
            throw new IllegalArgumentException("Embedding dimensions do not match the index.");
        }
        boolean nonZero = false;
        for (float value : values) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("Embedding contains a non-finite value.");
            }
            nonZero |= value != 0;
        }
        if (!nonZero) {
            throw new IllegalArgumentException("A zero vector cannot be ranked by cosine distance.");
        }
        return values;
    }
}
