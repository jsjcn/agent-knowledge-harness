package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.evaluation.RegressionStore;
import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.*;

@Repository
class JdbcRegressionStore implements RegressionStore {

    private static final Set<String> ANSWER_STATUSES = Set.of("ANSWERED", "PARTIAL", "INSUFFICIENT", "CONFLICT",
            "WAITING_CLARIFICATION", "WAITING_CONFIRMATION");

    private final JdbcClient jdbc;
    private final JdbcAccess access;
    private final ObjectMapper json;
    private final KnowledgeJson metadata;

    JdbcRegressionStore(JdbcClient jdbc, JdbcAccess access, ObjectMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
        this.metadata = new KnowledgeJson(json);
    }

    @Override
    @Transactional
    public CaseView register(String subject, CaseInput raw) {
        var value = validate(raw);
        var space = access.documentSpaceForUpdate(subject, value.documentId());
        space.requirePublish();
        var version = access.version(subject, value.documentId(), value.sourceVersionId(), false).view();
        if (!"READY".equals(version.ingestStatus()) || "REJECTED".equals(version.reviewStatus())) {
            throw new KnowledgeException(CONFLICT, "Register cases against an indexed, usable source version.");
        }
        boolean changedQuestion = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM regression_case WHERE document_id=:document AND case_key=:key
                    AND (question IS DISTINCT FROM :question OR rule_key IS DISTINCT FROM CAST(:rule AS text)))
                """).param("document", value.documentId()).param("key", value.caseKey())
                .param("question", value.question()).param("rule", value.ruleKey()).query(Boolean.class).single();
        if (changedQuestion) {
            throw new KnowledgeException(CONFLICT, "Keep the question and scope of an existing case; use a new case key for a different question.");
        }
        jdbc.sql("""
                INSERT INTO regression_case (space_id,document_id,source_version_id,case_key,question,rule_key,
                    expected_status,expected_amount,expected_unit,required_claims)
                VALUES (:space,:document,:version,:key,:question,:rule,:expected,:amount,:unit,CAST(:claims AS jsonb))
                ON CONFLICT (source_version_id,case_key) DO NOTHING
                """).param("space", space.id()).param("document", value.documentId()).param("version", value.sourceVersionId())
                .param("key", value.caseKey()).param("question", value.question()).param("rule", value.ruleKey())
                .param("expected", value.expectedStatus()).param("amount", value.expectedAmount()).param("unit", value.expectedUnit())
                .param("claims", metadata.write(value.requiredClaims()))
                .update();
        var saved = jdbc.sql("SELECT * FROM regression_case WHERE source_version_id=:version AND case_key=:key")
                .param("version", value.sourceVersionId()).param("key", value.caseKey())
                .query((rs, row) -> new CaseView(rs.getObject("id", UUID.class), definition(rs))).single();
        if (!saved.definition().equals(value)) {
            throw new KnowledgeException(CONFLICT, "An expectation for this case and source version is already registered.");
        }
        return saved;
    }

    /** Called inside the same transaction as publication. Select immutable expectations once. */
    void schedule(UUID documentId, UUID versionId, long revision, OffsetDateTime boundary, boolean archive) {
        jdbc.sql("""
                WITH prior AS (
                  SELECT version_id FROM document_release
                  WHERE document_id=:document AND introduced_revision < :revision
                    AND (retired_revision IS NULL OR retired_revision >= :revision)
                    AND effective_range @> CAST(:boundary AS timestamptz)
                ), before_cases AS (
                  SELECT DISTINCT ON (c.case_key) c.id,p.version_id
                  FROM prior p CROSS JOIN regression_case c JOIN document_version v ON v.id=c.source_version_id
                  JOIN document_version pv ON pv.id=p.version_id
                  WHERE c.document_id=:document AND v.version_no <= pv.version_no
                  ORDER BY c.case_key,v.version_no DESC
                ), after_cases AS (
                  SELECT DISTINCT ON (c.case_key) c.id
                  FROM regression_case c JOIN document_version v ON v.id=c.source_version_id
                  JOIN document_version nv ON nv.id=:version
                  WHERE c.document_id=:document AND v.version_no <= nv.version_no
                  ORDER BY c.case_key,v.version_no DESC
                )
                INSERT INTO regression_job (publication_revision,case_id,expected_version_id,phase,snapshot_revision,
                    as_of,expect_absent,due_at)
                SELECT CAST(:revision AS bigint),id,version_id,'BEFORE',CAST(:previous AS bigint),
                    CAST(:boundary AS timestamptz),false,now() FROM before_cases
                UNION ALL
                SELECT CAST(:revision AS bigint),id,CAST(:version AS uuid),'AFTER',CAST(:revision AS bigint),
                    CAST(:boundary AS timestamptz),CAST(:archive AS boolean),
                    greatest(now(),CAST(:boundary AS timestamptz)) FROM after_cases
                ON CONFLICT (publication_revision,case_id,phase) DO NOTHING
                """).param("revision", revision).param("previous", revision - 1).param("document", documentId)
                .param("version", versionId).param("boundary", boundary).param("archive", archive).update();
    }

    @Override
    public List<Run> runs(String subject, String projectKey, Long publicationRevision) {
        var space = access.space(subject, projectKey);
        space.requirePublish();
        return jdbc.sql("""
                SELECT j.*,c.case_key FROM regression_job j JOIN regression_case c ON c.id=j.case_id
                WHERE c.space_id=:space AND (CAST(:revision AS bigint) IS NULL OR j.publication_revision=:revision)
                ORDER BY j.publication_revision DESC,c.case_key,j.snapshot_revision LIMIT 100
                """).param("space", space.id()).param("revision", publicationRevision).query((rs, row) ->
                new Run(rs.getObject("id", UUID.class), rs.getLong("publication_revision"), rs.getString("case_key"),
                        rs.getString("phase"), rs.getLong("snapshot_revision"), rs.getObject("as_of", OffsetDateTime.class),
                        rs.getObject("due_at", OffsetDateTime.class), rs.getString("status"), rs.getInt("attempts"),
                        rs.getObject("expected_version_id", UUID.class), decode(rs.getString("result")))).list();
    }

    @Override
    @Transactional
    public Optional<Job> claim() {
        jdbc.sql("""
                UPDATE regression_job SET status='ERROR',lease_token=NULL,lease_until=NULL,
                    result='{"error":"LEASE_EXPIRED"}'::jsonb
                WHERE status='RUNNING' AND attempts=3 AND lease_until<=now()
                """).update();
        return jdbc.sql("""
                WITH next AS (
                  SELECT id FROM regression_job
                  WHERE attempts<3 AND ((status='QUEUED' AND due_at<=now()) OR (status='RUNNING' AND lease_until<=now()))
                  ORDER BY due_at,publication_revision,phase DESC,id FOR UPDATE SKIP LOCKED LIMIT 1
                ), claimed AS (
                  UPDATE regression_job j SET status='RUNNING',attempts=attempts+1,
                    lease_token=gen_random_uuid(),lease_until=now()+interval '5 minutes'
                  FROM next WHERE j.id=next.id RETURNING j.*
                )
                SELECT j.id AS job_id,j.lease_token,j.snapshot_revision,j.as_of,j.expected_version_id,j.expect_absent,c.*,
                    s.project_key,a.login_subject
                FROM claimed j JOIN regression_case c ON c.id=j.case_id JOIN knowledge_space s ON s.id=c.space_id
                JOIN knowledge_publication p ON p.revision=j.publication_revision JOIN app_user a ON a.id=p.approved_by
                """).query((rs, row) -> new Job(rs.getObject("job_id", UUID.class), rs.getObject("lease_token", UUID.class),
                rs.getString("login_subject"), rs.getString("project_key"), rs.getLong("snapshot_revision"),
                rs.getObject("as_of", OffsetDateTime.class), definition(rs), rs.getObject("expected_version_id", UUID.class),
                rs.getBoolean("expect_absent"))).optional();
    }

    @Override
    public void finish(Job job, Result result) {
        jdbc.sql("""
                UPDATE regression_job SET status=:status,result=CAST(:result AS jsonb),lease_token=NULL,lease_until=NULL
                WHERE id=:id AND lease_token=:token AND status='RUNNING'
                """).param("id", job.id()).param("token", job.lease())
                .param("status", result.failedChecks().isEmpty() ? "PASSED" : "FAILED").param("result", encode(result)).update();
    }

    @Override
    public void retry(Job job, String error) {
        jdbc.sql("""
                UPDATE regression_job SET status=CASE WHEN attempts>=3 THEN 'ERROR' ELSE 'QUEUED' END,
                    due_at=now()+interval '5 seconds'*attempts,result=CAST(:result AS jsonb),lease_token=NULL,lease_until=NULL
                WHERE id=:id AND lease_token=:token AND status='RUNNING'
                """).param("id", job.id()).param("token", job.lease())
                .param("result", encode(new Result(null, List.of(), error))).update();
    }

    private static CaseInput validate(CaseInput input) {
        var amount = normalized(input.expectedAmount());
        if (input.documentId() == null || input.sourceVersionId() == null || input.caseKey() == null
                || !input.caseKey().matches("[a-z][a-z0-9_-]{0,63}") || input.question() == null
                || input.question().isBlank() || input.question().length() > 500 || input.question().indexOf('\0') >= 0
                || (input.ruleKey() != null && !input.ruleKey().matches("[a-z][a-z0-9_]{0,63}"))
                || input.expectedStatus() == null || !ANSWER_STATUSES.contains(input.expectedStatus())
                || input.requiredClaims().size() > 5 || input.requiredClaims().stream()
                        .anyMatch(claim -> claim.isBlank() || claim.length() > 320 || claim.indexOf('\0') >= 0)
                || (!input.requiredClaims().isEmpty() && !Set.of("ANSWERED", "PARTIAL").contains(input.expectedStatus()))
                || ((amount == null) != (input.expectedUnit() == null))
                || (amount != null && (input.ruleKey() == null || !"ANSWERED".equals(input.expectedStatus())
                || !input.expectedUnit().matches("[A-Z][A-Z0-9_]{0,23}") || amount.signum() < 0 || amount.scale() > 6
                || amount.compareTo(new BigDecimal("1000000000000")) >= 0))) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid regression case or expected rule value.");
        }
        return new CaseInput(input.documentId(), input.sourceVersionId(), input.caseKey(), input.question().strip(),
                input.ruleKey(), input.expectedStatus(), amount, input.expectedUnit(),
                input.requiredClaims().stream().map(String::strip).toList());
    }

    private CaseInput definition(ResultSet rs) throws SQLException {
        return new CaseInput(rs.getObject("document_id", UUID.class), rs.getObject("source_version_id", UUID.class),
                rs.getString("case_key"), rs.getString("question"), rs.getString("rule_key"), rs.getString("expected_status"),
                normalized(rs.getBigDecimal("expected_amount")), rs.getString("expected_unit"),
                metadata.read(rs.getString("required_claims"), new TypeReference<List<String>>() {}));
    }

    private static BigDecimal normalized(BigDecimal amount) {
        return amount == null ? null : amount.stripTrailingZeros();
    }

    private String encode(Result result) {
        try {
            return json.writeValueAsString(result);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to encode regression result.", e);
        }
    }

    private Result decode(String value) {
        try {
            return value == null ? null : json.readValue(value, Result.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to decode regression result.", e);
        }
    }
}
