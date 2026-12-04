package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.catalog.IntakeStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

@Repository
class JdbcIntakeStore implements IntakeStore {
    private static final String METADATA = """
            id,uploader,upload_key,fingerprint,title,filename,byte_size,object_key,source,source_key,reviewer,
            status,lease_token,attempts,suggestion,decision,decided_by,decided_at,filed_document,filed_version,error_code,created_at
            """;
    private final JdbcClient jdbc;
    private final KnowledgeJson json;

    JdbcIntakeStore(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.json = new KnowledgeJson(mapper);
    }

    @Override
    @Transactional
    public Item reserve(Upload upload) {
        jdbc.sql("""
                INSERT INTO document_intake(id,uploader,upload_key,fingerprint,title,filename,byte_size,object_key,
                    source,source_key,reviewer,status)
                VALUES (:id,:uploader,:key,:fingerprint,:title,:filename,:bytes,:object,CAST(:source AS jsonb),
                    :sourceKey,:reviewer,'STAGING')
                ON CONFLICT (uploader,upload_key) DO NOTHING
                """).param("id", upload.id()).param("uploader", upload.uploader()).param("key", upload.uploadKey())
                .param("fingerprint", upload.fingerprint()).param("title", upload.title()).param("filename", upload.filename())
                .param("bytes", upload.byteSize()).param("object", upload.objectKey()).param("source", json.write(upload.source()))
                .param("sourceKey", upload.sourceKey()).param("reviewer", upload.reviewer()).update();
        return jdbc.sql("SELECT " + METADATA + ",NULL AS blocks FROM document_intake WHERE uploader=:uploader AND upload_key=:key")
                .param("uploader", upload.uploader()).param("key", upload.uploadKey()).query(this::map).single();
    }

    @Override
    public void queued(UUID id) {
        jdbc.sql("UPDATE document_intake SET status='QUEUED' WHERE id=:id AND status='STAGING'").param("id", id).update();
    }

    @Override
    @Transactional
    public Optional<Item> claim() {
        jdbc.sql("""
                UPDATE document_intake SET status='FAILED',lease_token=NULL,lease_until=NULL,error_code='PREPROCESSING_LEASE_EXHAUSTED'
                WHERE status='PROCESSING' AND lease_until<=now() AND attempts>=3
                """).update();
        return jdbc.sql("""
                WITH pending AS (
                    SELECT id FROM document_intake WHERE attempts<3
                        AND (status='QUEUED' OR (status='PROCESSING' AND lease_until<=now()))
                    ORDER BY attempts,created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE document_intake item SET status='PROCESSING',lease_token=:token,
                    lease_until=now()+interval '5 minutes',attempts=attempts+1
                FROM pending WHERE item.id=pending.id RETURNING item.*
                """).param("token", UUID.randomUUID()).query(this::map).optional();
    }

    @Override
    public void complete(Item lease, List<SourceBlock> blocks, Suggestion suggestion) {
        jdbc.sql("""
                UPDATE document_intake SET status='REVIEW',lease_token=NULL,lease_until=NULL,error_code=NULL,
                    blocks=CAST(:blocks AS jsonb),suggestion=CAST(:suggestion AS jsonb)
                WHERE id=:id AND status='PROCESSING' AND lease_token=:token AND lease_until>now()
                """).param("id", lease.upload().id()).param("token", lease.leaseToken()).param("blocks", json.write(blocks))
                .param("suggestion", json.write(suggestion)).update();
    }

    @Override
    public void fail(Item lease, String code, boolean retry) {
        jdbc.sql("""
                UPDATE document_intake SET status=:status,lease_token=NULL,lease_until=NULL,error_code=:code
                WHERE id=:id AND status='PROCESSING' AND lease_token=:token
                """).param("id", lease.upload().id()).param("token", lease.leaseToken()).param("code", code)
                .param("status", retry && lease.attempts() < 3 ? Status.QUEUED.name() : Status.FAILED.name()).update();
    }

    @Override
    public Optional<Item> find(String subject, UUID id) {
        return jdbc.sql("SELECT * FROM document_intake WHERE id=:id AND (uploader=:subject OR reviewer=:subject)")
                .param("id", id).param("subject", subject).query(this::map).optional();
    }

    @Override
    public List<Item> list(String subject, int page) {
        return jdbc.sql("SELECT " + METADATA + """
                ,NULL AS blocks FROM document_intake WHERE uploader=:subject OR reviewer=:subject
                ORDER BY created_at DESC,id LIMIT 25 OFFSET :offset
                """).param("subject", subject).param("offset", page * 25).query(this::map).list();
    }

    @Override
    public void decide(UUID id, String subject, Decision decision) {
        jdbc.sql("""
                UPDATE document_intake SET status='CONFIRMING',decision=CAST(:decision AS jsonb),decided_by=:subject,decided_at=now()
                WHERE id=:id AND status='REVIEW' AND (uploader=:subject OR reviewer=:subject)
                """).param("id", id).param("subject", subject).param("decision", json.write(decision)).update();
    }

    @Override
    public void filed(UUID id, String subject, VersionView version) {
        jdbc.sql("""
                UPDATE document_intake SET status='FILED',filed_document=:document,filed_version=:version
                WHERE id=:id AND status='CONFIRMING' AND decided_by=:subject
                """).param("id", id).param("subject", subject).param("document", version.documentId())
                .param("version", version.versionId()).update();
    }

    @Override
    public Optional<Mapping> mapping(String sourceKey, String trustedUploader) {
        return jdbc.sql("""
                SELECT project_key FROM intake_source_mapping WHERE source_key=:source AND trusted_uploader=:uploader
                """).param("source", sourceKey).param("uploader", trustedUploader).query(String.class).optional()
                .map(project -> new Mapping(sourceKey, trustedUploader, project));
    }

    @Override
    public void saveMapping(String subject, Mapping mapping) {
        jdbc.sql("""
                INSERT INTO intake_source_mapping(source_key,trusted_uploader,project_key,saved_by)
                VALUES (:source,:uploader,:project,:subject)
                ON CONFLICT(source_key) DO UPDATE SET trusted_uploader=excluded.trusted_uploader,
                    project_key=excluded.project_key,saved_by=excluded.saved_by,saved_at=now()
                """).param("source", mapping.sourceKey()).param("uploader", mapping.trustedUploader())
                .param("project", mapping.projectKey()).param("subject", subject).update();
    }

    private Item map(ResultSet rs, int index) throws SQLException {
        var upload = new Upload(rs.getObject("id", UUID.class), rs.getString("uploader"), rs.getString("upload_key"),
                rs.getString("fingerprint"), rs.getString("title"), rs.getString("filename"), rs.getLong("byte_size"),
                rs.getString("object_key"), json.read(rs.getString("source"), new TypeReference<SourceMetadata>() {}),
                rs.getString("source_key"), rs.getString("reviewer"));
        return new Item(upload, Status.valueOf(rs.getString("status")), rs.getObject("lease_token", UUID.class),
                rs.getInt("attempts"), json.read(rs.getString("blocks"), new TypeReference<List<SourceBlock>>() {}),
                json.read(rs.getString("suggestion"), new TypeReference<Suggestion>() {}),
                json.read(rs.getString("decision"), new TypeReference<Decision>() {}), rs.getString("decided_by"),
                rs.getObject("decided_at", OffsetDateTime.class), rs.getObject("filed_document", UUID.class),
                rs.getObject("filed_version", UUID.class), rs.getString("error_code"), rs.getObject("created_at", OffsetDateTime.class));
    }
}
