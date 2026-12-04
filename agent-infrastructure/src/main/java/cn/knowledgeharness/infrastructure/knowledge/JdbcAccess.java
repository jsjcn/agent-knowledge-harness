package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.FORBIDDEN;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

@Component
class JdbcAccess {

    // Reused by search so authorization and ranking share the same database statement.
    static final String VISIBLE_SPACES = """
            SELECT s.id AS space_id, s.scope, s.project_key, s.display_name, s.routing_hints, a.id AS actor_id,
                CASE WHEN s.scope = 'GLOBAL' THEN a.team_role = 'KNOWLEDGE_ADMIN'
                    ELSE pm.role IN ('OWNER','EDITOR') END AS can_edit,
                CASE WHEN s.scope = 'GLOBAL' THEN a.team_role = 'KNOWLEDGE_ADMIN'
                    ELSE pm.role = 'OWNER' END AS can_publish
            FROM knowledge_space s
            CROSS JOIN app_user a
            LEFT JOIN project_member pm ON pm.space_id = s.id AND pm.user_id = a.id AND pm.enabled
            WHERE a.login_subject = :subject AND a.enabled AND (s.scope = 'GLOBAL' OR pm.user_id IS NOT NULL)
            """;

    private static final String VERSION_STATUS = """
            CASE WHEN v.review_status = 'REJECTED' THEN 'ARCHIVED'
                 WHEN v.review_status <> 'APPROVED' THEN v.review_status
                 WHEN EXISTS (SELECT 1 FROM document_release r WHERE r.version_id = v.id
                     AND r.retired_revision IS NULL AND r.effective_range @> now()) THEN 'ACTIVE'
                 WHEN EXISTS (SELECT 1 FROM document_release r WHERE r.version_id = v.id
                     AND r.retired_revision IS NULL AND lower(r.effective_range) > now()) THEN 'PENDING'
                 WHEN EXISTS (SELECT 1 FROM document_release r WHERE r.document_id = v.document_id
                     AND r.retired_revision IS NULL AND r.effective_range @> now()) THEN 'SUPERSEDED'
                 ELSE 'ARCHIVED' END AS knowledge_status
            """;

    private final JdbcClient jdbc;
    private final KnowledgeJson json;

    JdbcAccess(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.json = new KnowledgeJson(mapper);
    }

    Space space(String subject, String projectKey) {
        return jdbc.sql("SELECT * FROM (" + VISIBLE_SPACES + ") a WHERE a.project_key IS NOT DISTINCT FROM CAST(:project AS text)")
                .param("subject", subject).param("project", projectKey)
                .query((rs, row) -> space(rs)).optional().orElseThrow(KnowledgeException::notFound);
    }

    Space documentSpaceForUpdate(String subject, UUID documentId) {
        return jdbc.sql("SELECT a.* FROM document d JOIN (" + VISIBLE_SPACES
                        + ") a ON a.space_id = d.space_id WHERE d.id = :document FOR UPDATE OF d")
                .param("subject", subject).param("document", documentId)
                .query((rs, row) -> space(rs)).optional().orElseThrow(KnowledgeException::notFound);
    }

    VersionRow version(String subject, UUID documentId, UUID versionId, boolean lock) {
        return jdbc.sql("SELECT v.*, a.project_key, a.scope, a.actor_id, a.can_edit, a.can_publish, "
                        + VERSION_STATUS + " FROM document_version v JOIN (" + VISIBLE_SPACES + ") a"
                        + " ON a.space_id = v.space_id WHERE v.document_id = :document AND v.id = :version"
                        + " AND (a.can_edit OR v.review_status = 'APPROVED')" + (lock ? " FOR UPDATE OF v" : ""))
                .param("subject", subject).param("document", documentId).param("version", versionId)
                .query((rs, row) -> new VersionRow(versionView(rs), space(rs), rs.getString("object_key")))
                .optional().orElseThrow(KnowledgeException::notFound);
    }

    List<VersionView> versions(String subject, UUID documentId) {
        var versions = jdbc.sql("SELECT v.*,a.project_key," + VERSION_STATUS
                        + " FROM document_version v JOIN (" + VISIBLE_SPACES + ") a ON a.space_id = v.space_id"
                        + " WHERE v.document_id = :document AND (a.can_edit OR v.review_status = 'APPROVED')"
                        + " ORDER BY v.version_no")
                .param("subject", subject).param("document", documentId)
                .query((rs, row) -> versionView(rs)).list();
        if (versions.isEmpty()) {
            throw KnowledgeException.notFound();
        }
        return versions;
    }

    List<SpaceView> visibleSpaces(String subject) {
        return jdbc.sql(VISIBLE_SPACES + " ORDER BY s.scope,s.project_key").param("subject", subject)
                .query((rs, row) -> new SpaceView(rs.getObject("space_id", UUID.class), rs.getString("scope"),
                        rs.getString("project_key"), rs.getString("display_name"), rs.getBoolean("can_edit"),
                        rs.getBoolean("can_publish"), json.read(rs.getString("routing_hints"), new TypeReference<RoutingHints>() {} ))).list();
    }

    DocumentPage documents(String subject, String project, String title, int page, int size) {
        space(subject, project);
        var rows = jdbc.sql("""
                SELECT * FROM (
                  SELECT DISTINCT ON (v.document_id) v.*,a.project_key,
                """ + VERSION_STATUS + """
                  FROM document_version v JOIN (
                """ + VISIBLE_SPACES + """
                  ) a ON a.space_id=v.space_id
                  WHERE a.project_key IS NOT DISTINCT FROM CAST(:project AS text)
                    AND (a.can_edit OR v.review_status='APPROVED')
                  ORDER BY v.document_id,v.version_no DESC
                ) latest
                WHERE strpos(lower(latest.title),lower(:title)) > 0 OR :title = ''
                ORDER BY latest.updated_at DESC,latest.document_id
                LIMIT :limit OFFSET :offset
                """).param("subject", subject).param("project", project).param("title", title)
                .param("limit", size + 1).param("offset", (long) page * size)
                .query((rs, row) -> versionView(rs)).list();
        return new DocumentPage(rows.stream().limit(size).toList(), page, size, rows.size() > size);
    }

    static Anchor anchor(ResultSet rs) throws SQLException {
        var array = rs.getArray("anchor_region");
        Region region = null;
        if (array != null) {
            var coords = (Integer[]) array.getArray();
            region = new Region(coords[0], coords[1], coords[2], coords[3], coords[4], coords[5]);
        }
        return new Anchor(rs.getObject("page_number", Integer.class), rs.getString("section"),
                rs.getObject("line_start", Integer.class), rs.getObject("line_end", Integer.class),
                rs.getObject("paragraph_number", Integer.class), rs.getString("extraction"),
                rs.getObject("ocr_confidence", Double.class), region);
    }

    private static Space space(ResultSet rs) throws SQLException {
        return new Space(rs.getObject("space_id", UUID.class), rs.getObject("actor_id", UUID.class),
                rs.getString("scope"), rs.getString("project_key"), rs.getBoolean("can_edit"),
                rs.getBoolean("can_publish"));
    }

    private static VersionView versionView(ResultSet rs) throws SQLException {
        return new VersionView(rs.getObject("document_id", UUID.class), rs.getObject("id", UUID.class),
                rs.getObject("space_id", UUID.class), rs.getString("project_key"), rs.getInt("version_no"),
                rs.getObject("previous_version_id", UUID.class), rs.getString("title"), rs.getString("original_filename"),
                rs.getString("media_type"), rs.getLong("byte_size"), rs.getString("sha256"),
                Authority.valueOf(rs.getString("authority")), rs.getString("ingest_status"),
                rs.getString("review_status"), rs.getString("knowledge_status"), rs.getInt("chunk_count"),
                rs.getInt("attempt_count"), rs.getString("error_code"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class),
                sourceMetadata(rs));
    }

    static SourceMetadata sourceMetadata(ResultSet rs) throws SQLException {
        String role = rs.getString("source_role");
        return role == null ? null : new SourceMetadata(rs.getString("source_url"), rs.getString("source_locator"),
                SourceRole.valueOf(role));
    }

    record Space(UUID id, UUID actorId, String scope, String projectKey, boolean canEdit, boolean canPublish) {
        void requireEdit() {
            if (!canEdit) {
                throw new KnowledgeException(FORBIDDEN, "Document editing requires an editor or owner.");
            }
        }

        void requirePublish() {
            if (!canPublish) {
                throw new KnowledgeException(FORBIDDEN, "Knowledge publication requires an owner.");
            }
        }
    }

    record VersionRow(VersionView view, Space space, String objectKey) {
    }
}
