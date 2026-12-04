package cn.knowledgeharness.knowledge.indexing;

import java.util.List;

public interface SearchTerms {

    List<String> tokenize(String text);
}
