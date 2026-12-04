package cn.knowledgeharness.runtime;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static cn.knowledgeharness.runtime.AgentModel.TaskView;

public interface AgentConversations {
    record Conversation(UUID id, String title, long lastTurn, OffsetDateTime updatedAt) { }

    record Turn(long number, TaskView task) { }

    record Page(Conversation conversation, List<Turn> turns, Long before) { }

    record TurnId(long number, UUID taskId) { }

    record History(Conversation conversation, List<TurnId> turns, Long before) { }

    /** A scoped topic from a previous user turn. It is input context for the next search. */
    record Context(boolean requested, String projectKey, String userTopic) {
        public static final Context NONE = new Context(false, null, null);

        public boolean available() { return userTopic != null; }
    }

    Conversation create(String subject);

    List<Conversation> list(String subject);

    History history(String subject, UUID conversationId, Long before);
}
