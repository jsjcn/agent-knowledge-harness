package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.runtime.AgentConversations;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.INVALID_REQUEST;

@Repository
class JdbcAgentConversations implements AgentConversations {
    private static final int PAGE_SIZE = 20;
    private static final String VISIBLE_TASK = """
            AND EXISTS (SELECT 1 FROM visible v WHERE v.project_key IS NOT DISTINCT FROM t.project_key)
            AND NOT EXISTS (SELECT 1 FROM unnest(t.scope_keys) AS target(key)
                WHERE target.key <> 'GLOBAL'
                  AND NOT EXISTS (SELECT 1 FROM visible v WHERE v.project_key=target.key))
            """;
    private static final String OWNED = """
            WITH visible AS MATERIALIZED (
            """ + JdbcAccess.VISIBLE_SPACES + """
            )
            SELECT c.id,c.last_turn,c.updated_at,
                (SELECT left(t.original_query, 48) FROM agent_task t WHERE t.conversation_id=c.id
            """ + VISIBLE_TASK + """
                 ORDER BY t.turn_no LIMIT 1) AS title
            FROM agent_conversation c JOIN app_user u ON u.id=c.user_id
            WHERE u.enabled AND u.login_subject=:subject
            """;

    private final JdbcClient jdbc;

    JdbcAgentConversations(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Conversation create(String subject) {
        return jdbc.sql("""
                INSERT INTO agent_conversation (id,user_id)
                SELECT :id,id FROM app_user WHERE enabled AND login_subject=:subject
                RETURNING id,last_turn,updated_at,NULL::text AS title
                """).param("id", UUID.randomUUID()).param("subject", subject)
                .query(JdbcAgentConversations::conversation).optional().orElseThrow(KnowledgeException::notFound);
    }

    @Override
    public List<Conversation> list(String subject) {
        return jdbc.sql(OWNED + " ORDER BY c.updated_at DESC,c.id LIMIT 50").param("subject", subject)
                .query(JdbcAgentConversations::conversation).list();
    }

    @Override
    public History history(String subject, UUID conversationId, Long before) {
        if (before != null && before < 1) {
            throw new KnowledgeException(INVALID_REQUEST, "Use a positive turn number.");
        }
        var conversation = jdbc.sql(OWNED + " AND c.id=:conversation")
                .param("subject", subject).param("conversation", conversationId)
                .query(JdbcAgentConversations::conversation).optional().orElseThrow(KnowledgeException::notFound);
        var descending = jdbc.sql("""
                WITH visible AS MATERIALIZED (
                """ + JdbcAccess.VISIBLE_SPACES + """
                )
                SELECT t.turn_no,t.id FROM agent_task t JOIN app_user u
                    ON u.id=t.user_id AND u.enabled AND u.login_subject=:subject
                WHERE t.conversation_id=:conversation AND t.turn_no<:before
                """ + VISIBLE_TASK + """
                ORDER BY t.turn_no DESC LIMIT :limit
                """).param("subject", subject).param("conversation", conversationId)
                .param("before", before == null ? conversation.lastTurn() + 1 : before)
                .param("limit", PAGE_SIZE + 1)
                .query((rs, row) -> new TurnId(rs.getLong("turn_no"), rs.getObject("id", UUID.class))).list();
        var page = descending.subList(0, Math.min(descending.size(), PAGE_SIZE));
        return new History(conversation, List.copyOf(page.reversed()),
                descending.size() > PAGE_SIZE ? page.getLast().number() : null);
    }

    private static Conversation conversation(ResultSet rs, int row) throws SQLException {
        return new Conversation(rs.getObject("id", UUID.class), rs.getString("title"), rs.getLong("last_turn"),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
