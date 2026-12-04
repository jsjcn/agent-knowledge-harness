package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.task.KnowledgeFeedback;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.*;

@Repository
class JdbcKnowledgeFeedback implements KnowledgeFeedback {

    private static final String ENTRIES = """
            SELECT f.*, t.original_query,s.project_key FROM knowledge_feedback f
            JOIN agent_task t ON t.id=f.task_id JOIN knowledge_space s ON s.id=f.space_id
            """;

    private final JdbcClient jdbc;
    private final JdbcAccess access;

    JdbcKnowledgeFeedback(JdbcClient jdbc, JdbcAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    @Override
    @Transactional
    public Entry submit(String subject, UUID taskId, String key, Submission input) {
        String comment = input.comment() == null || input.comment().isBlank() ? null : input.comment().strip();
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}") || input.category() == null
                || input.answerVersion() < 1 || (comment != null && (comment.length() > 1000 || comment.indexOf('\0') >= 0))) {
            throw new KnowledgeException(INVALID_REQUEST, "Provide a valid idempotency key, answer version and feedback category.");
        }
        var target = jdbc.sql("""
                SELECT t.user_id,a.space_id,t.state_version,t.status,
                    CAST(:evidence AS uuid) IS NULL OR EXISTS (
                        SELECT 1 FROM jsonb_array_elements(t.result->'citations') c WHERE c->>'evidenceId'=CAST(:evidence AS text)
                    ) AS valid_evidence
                FROM agent_task t JOIN (
                """ + JdbcAccess.VISIBLE_SPACES + """
                ) a ON a.actor_id=t.user_id AND a.project_key IS NOT DISTINCT FROM t.project_key
                WHERE t.id=:task AND t.result IS NOT NULL
                AND cardinality(t.scope_keys)=0
                """).param("task", taskId).param("subject", subject).param("evidence", input.evidenceId())
                .query((rs, row) -> new Target(rs.getObject("user_id", UUID.class), rs.getObject("space_id", UUID.class),
                        rs.getLong("state_version"), rs.getString("status"), rs.getBoolean("valid_evidence")))
                .optional().orElseThrow(KnowledgeException::notFound);
        if (!"COMPLETED".equals(target.status()) || target.version() != input.answerVersion()) {
            throw new KnowledgeException(CONFLICT, "Feedback must refer to the current completed answer.");
        }
        if (!target.validEvidence()) {
            throw new KnowledgeException(INVALID_REQUEST, "The evidence is not a citation in the selected answer.");
        }
        jdbc.sql("""
                INSERT INTO knowledge_feedback (task_id,answer_version,space_id,author_id,evidence_id,category,comment,request_key)
                VALUES (:task,:version,:space,:actor,:evidence,:category,:comment,:key)
                ON CONFLICT (task_id,author_id,request_key) DO NOTHING
                """).param("task", taskId).param("version", input.answerVersion()).param("space", target.space())
                .param("actor", target.actor()).param("evidence", input.evidenceId()).param("category", input.category().name())
                .param("comment", comment).param("key", key).update();
        var entry = jdbc.sql(ENTRIES + " WHERE f.task_id=:task AND f.author_id=:actor AND f.request_key=:key")
                .param("task", taskId).param("actor", target.actor()).param("key", key)
                .query(JdbcKnowledgeFeedback::entry).single();
        if (entry.category() != input.category() || !Objects.equals(entry.evidenceId(), input.evidenceId())
                || !Objects.equals(entry.comment(), comment) || entry.answerVersion() != input.answerVersion()) {
            throw new KnowledgeException(CONFLICT, "The idempotency key was used for different feedback.");
        }
        return entry;
    }

    @Override
    public List<Entry> list(String subject, String projectKey) {
        var space = access.space(subject, projectKey);
        space.requirePublish();
        return jdbc.sql(ENTRIES + " WHERE f.space_id=:space ORDER BY f.created_at DESC,f.id LIMIT 100")
                .param("space", space.id()).query(JdbcKnowledgeFeedback::entry).list();
    }

    void resolve(UUID space, List<UUID> ids, long revision) {
        if (ids.isEmpty()) {
            return;
        }
        int resolved = jdbc.sql("""
                UPDATE knowledge_feedback SET resolved_revision=:revision
                WHERE id IN (:ids) AND space_id=:space AND resolved_revision IS NULL
                """).param("ids", ids).param("space", space).param("revision", revision).update();
        if (resolved != ids.size()) {
            throw new KnowledgeException(CONFLICT, "Each feedback item must be unresolved and belong to the publishing scope.");
        }
    }

    private static Entry entry(ResultSet rs, int row) throws SQLException {
        return new Entry(rs.getObject("id", UUID.class), rs.getObject("task_id", UUID.class), rs.getLong("answer_version"),
                rs.getString("project_key"), rs.getString("original_query"), Category.valueOf(rs.getString("category")),
                rs.getObject("evidence_id", UUID.class), rs.getString("comment"), rs.getObject("resolved_revision", Long.class),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    private record Target(UUID actor, UUID space, long version, String status, boolean validEvidence) { }
}
