package cn.knowledgeharness.knowledge.indexing;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.Format;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SourceBlock;

public interface DocumentParser {

    List<SourceBlock> parse(Path file, Format format) throws IOException;

    final class TemporaryFailure extends IOException {
        private final String code;

        public TemporaryFailure(String code, Throwable cause) {
            super(code, cause);
            this.code = code;
        }

        public String code() { return code; }
    }
}
