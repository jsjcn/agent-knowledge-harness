package cn.knowledgeharness.runtime;

import java.util.List;
import java.util.UUID;

import cn.knowledgeharness.retrieval.SearchModel.Snapshot;
import static cn.knowledgeharness.runtime.AgentModel.Event;
import static cn.knowledgeharness.runtime.AgentCheckpoints.Checkpoint;

public interface AgentRunLog {

    void start(UUID taskId, String subject, String question, String projectKey, Snapshot snapshot,
               Checkpoint checkpoint, boolean scopeExplicit);

    void append(UUID taskId, String subject, String question, String projectKey, Snapshot snapshot,
                Checkpoint checkpoint, boolean scopeExplicit, UUID conversationId, long expectedTurn,
                boolean contextRequested);

    AgentConversations.Context conversationContext(UUID taskId, String subject);

    void step(UUID taskId, long version, String node, String outcome, long elapsedMs);

    void finish(UUID taskId, long version, String outcome, Long revision);

    List<Event> events(UUID taskId, String subject, long afterSequence);
}
