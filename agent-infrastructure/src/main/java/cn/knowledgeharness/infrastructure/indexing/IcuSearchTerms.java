package cn.knowledgeharness.infrastructure.indexing;

import cn.knowledgeharness.knowledge.indexing.SearchTerms;
import com.ibm.icu.text.BreakIterator;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class IcuSearchTerms implements SearchTerms {

    @Override
    public List<String> tokenize(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        BreakIterator words = BreakIterator.getWordInstance(Locale.SIMPLIFIED_CHINESE);
        words.setText(normalized);
        var tokens = new ArrayList<String>();
        for (int start = words.first(), end; (end = words.next()) != BreakIterator.DONE; start = end) {
            String token = normalized.substring(start, end);
            if (token.codePoints().anyMatch(Character::isLetterOrDigit)) {
                tokens.add(token.length() <= 160 ? token : token.substring(0, token.offsetByCodePoints(0, 80)));
            }
        }
        return tokens;
    }
}
