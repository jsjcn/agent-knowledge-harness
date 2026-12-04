package cn.knowledgeharness.runtime;

import java.util.List;
import java.util.regex.Pattern;

import static cn.knowledgeharness.runtime.AgentModel.ProjectOption;

final class ConversationMemory {
    private static final Pattern REFERENCE = Pattern.compile(
            "^(那|所以|刚才|上[一个条次轮]|上述|前面|这个|这条|这件|该[条项笔次]|它|他们|它们)"
            + "|^(?:实际)?(?:用了多久|花了多久|谁签收|谁确认|谁负责|有(?:没有)?超时|是否超时|超时了?吗|"
            + "还适用吗|什么时候(?:上线|生效)|依据(?:是什么|呢)|负责人是谁|出处呢|流程呢|步骤呢|还有呢|再详细一点)"
            + "|^(?:what|how|who|when)\\b.{0,80}\\b(?:it|that|this|they)\\b",
            Pattern.CASE_INSENSITIVE);

    private ConversationMemory() { }

    static boolean needsPreviousTurn(String question, List<ProjectOption> scopes, boolean scopeSelected) {
        if (scopeSelected && (question.startsWith("这个项目") || question.startsWith("该项目"))) return false;
        return REFERENCE.matcher(question.strip()).find()
                && QuestionPlanner.identifiers(question).isEmpty()
                && !QuestionPlanner.hasScopeClue(question, scopes);
    }

    static String addTopic(String question, String userTopic) {
        return question + "\n前文提到的查询对象（只用于理解本次问题）：" + userTopic;
    }

    static String searchQuery(String question, String userTopic) {
        var identifiers = userTopic == null ? List.<String>of() : QuestionPlanner.identifiers(userTopic);
        String topic = identifiers.isEmpty() ? userTopic : String.join(" ", identifiers);
        String query = topic == null ? question : question + " " + topic;
        return query.substring(0, Math.min(500, query.length())).strip();
    }
}
