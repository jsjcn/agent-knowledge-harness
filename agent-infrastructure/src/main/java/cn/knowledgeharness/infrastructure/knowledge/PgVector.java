package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.indexing.EmbeddingPort;
import java.util.StringJoiner;

final class PgVector {

    private PgVector() {
    }

    static String literal(float[] values) {
        var literal = new StringJoiner(",", "[", "]");
        for (float value : EmbeddingPort.requireValid(values)) {
            literal.add(Float.toString(value));
        }
        return literal.toString();
    }
}
