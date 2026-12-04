package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.text.Normalizer;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.CONFLICT;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.INVALID_REQUEST;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

@Repository
class JdbcKnowledgeCatalog implements KnowledgeCatalog {

    private final JdbcClient jdbc;
    private final JdbcAccess access;
    private final JdbcPublication publications;
    private final KnowledgeJson json;

    JdbcKnowledgeCatalog(JdbcClient jdbc, JdbcAccess access, JdbcPublication publications, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.access = access;
        this.publications = publications;
        this.json = new KnowledgeJson(mapper);
    }

    @Override
    @Transactional
    public UploadReservation reserveUpload(String subject, UploadCommand command) {
        UUID actor = jdbc.sql("SELECT id FROM app_user WHERE login_subject = :subject AND enabled FOR UPDATE")
                .param("subject", subject).query(UUID.class).optional().orElseThrow(KnowledgeException::notFound);
        var existing = jdbc.sql("""
                SELECT document_id, id, upload_fingerprint FROM document_version
                WHERE created_by = :actor AND upload_key = :uploadKey
                """).param("actor", actor).param("uploadKey", command.idempotencyKey())
                .query((rs, row) -> new StoredUpload(rs.getObject("document_id", UUID.class),
                        rs.getObject("id", UUID.class), rs.getString("upload_fingerprint"))).optional();
        if (existing.isPresent()) {
            var previous = existing.get();
            var version = access.version(subject, previous.documentId(), previous.versionId(), false);
            version.space().requireEdit();
            if (!previous.fingerprint().equals(command.fingerprint())) {
                throw new KnowledgeException(CONFLICT, "Idempotency-Key is already bound to another upload.");
            }
            return new UploadReservation(version.view(), version.objectKey());
        }

        UUID document = command.documentId();
        JdbcAccess.Space space;
        if (document == null) {
            space = access.space(subject, command.projectKey());
            space.requireEdit();
            document = UUID.randomUUID();
            jdbc.sql("INSERT INTO document (id,space_id,created_by) VALUES (:doc,:space,:actor)")
                    .param("doc", document).param("space", space.id()).param("actor", actor).update();
        } else {
            space = access.documentSpaceForUpdate(subject, document);
            space.requireEdit();
            if (command.projectKey() != null && !command.projectKey().equals(space.projectKey())) {
                throw KnowledgeException.notFound();
            }
        }
        var prior = jdbc.sql("""
                SELECT id,version_no FROM document_version WHERE document_id = :doc
                ORDER BY version_no DESC LIMIT 1
                """).param("doc", document)
                .query((rs, row) -> new VersionNumber(rs.getObject("id", UUID.class), rs.getInt("version_no")))
                .optional().orElse(new VersionNumber(null, 0));
        UUID version = UUID.randomUUID();
        String objectKey = space.id() + "/" + document + "/" + version;
        var source = command.sourceMetadata();
        jdbc.sql("""
                INSERT INTO document_version (id,document_id,space_id,version_no,previous_version_id,created_by,
                    upload_key,upload_fingerprint,title,original_filename,media_type,byte_size,sha256,object_key,
                    authority,ingest_status,source_url,source_locator,source_role,prepared_blocks)
                VALUES (:version,:document,:space,:number,:previous,:actor,:key,:fingerprint,:title,:filename,:mime,
                    :bytes,:hash,:object,:authority,'STAGING',:sourceUrl,:sourceLocator,:sourceRole,CAST(:prepared AS jsonb))
                """).param("version", version).param("document", document).param("space", space.id())
                .param("number", prior.number() + 1).param("previous", prior.id()).param("actor", actor)
                .param("key", command.idempotencyKey()).param("fingerprint", command.fingerprint())
                .param("title", command.title()).param("filename", command.filename())
                .param("mime", command.format().mediaType()).param("bytes", command.byteSize())
                .param("hash", command.sha256()).param("object", objectKey)
                .param("authority", command.authority().name()).param("sourceUrl", source == null ? null : source.url())
                .param("sourceLocator", source == null ? null : source.locator())
                .param("sourceRole", source == null ? null : source.role().name())
                .param("prepared", json.write(command.prepared())).update();
        event(version, "UPLOAD_RESERVED", null);
        return new UploadReservation(access.version(subject, document, version, false).view(), objectKey);
    }

    @Override
    @Transactional
    public void uploadStored(UUID versionId) {
        int updated = jdbc.sql("""
                UPDATE document_version SET ingest_status = 'UPLOADED', error_code = NULL,
                    updated_at = now(), next_attempt_at = now()
                WHERE id = :id AND (ingest_status = 'STAGING' OR error_code = 'UPLOAD_FAILED')
                """).param("id", versionId).update();
        if (updated == 1) {
            event(versionId, "UPLOAD_STORED", null);
        }
    }

    @Override
    @Transactional
    public void uploadFailed(UUID versionId) {
        int updated = jdbc.sql("""
                UPDATE document_version SET ingest_status = 'FAILED', error_code = 'UPLOAD_FAILED', updated_at = now()
                WHERE id = :id AND ingest_status = 'STAGING'
                """).param("id", versionId).update();
        if (updated == 1) {
            event(versionId, "UPLOAD_FAILED", "UPLOAD_FAILED");
        }
    }

    @Override
    @Transactional
    public Optional<IngestJob> claimIngestJob() {
        jdbc.sql("""
                WITH expired AS (
                    UPDATE document_version SET ingest_status = 'FAILED', lease_token = NULL, lease_until = NULL,
                        error_code = 'INGESTION_LEASE_EXHAUSTED', updated_at = now()
                    WHERE ingest_status = 'PROCESSING' AND lease_until <= now() AND attempt_count = 3
                    RETURNING id
                )
                INSERT INTO document_ingest_event(version_id,event_type,detail_code)
                SELECT id,'INDEX_FAILED','INGESTION_LEASE_EXHAUSTED' FROM expired
                """).update();
        var claimed = jdbc.sql("""
                WITH next AS (
                    SELECT id FROM document_version
                    WHERE attempt_count < 3
                      AND ((ingest_status = 'UPLOADED' AND next_attempt_at <= now())
                          OR (ingest_status = 'PROCESSING' AND lease_until <= now()))
                    ORDER BY next_attempt_at,created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE document_version v SET ingest_status = 'PROCESSING', attempt_count = attempt_count + 1,
                    lease_token = :token, lease_until = now() + interval '5 minutes', updated_at = now()
                FROM next WHERE v.id = next.id
                RETURNING v.id,v.space_id,v.original_filename,v.object_key,v.lease_token,v.attempt_count,v.prepared_blocks
                """).param("token", UUID.randomUUID()).query((rs, row) ->
                    new IngestJob(rs.getObject("id", UUID.class), rs.getObject("space_id", UUID.class),
                            rs.getString("original_filename"), rs.getString("object_key"),
                            rs.getObject("lease_token", UUID.class), rs.getInt("attempt_count"),
                            json.read(rs.getString("prepared_blocks"), new TypeReference<List<SourceBlock>>() {}))).optional();
        claimed.ifPresent(job -> event(job.versionId(), "INDEX_STARTED", null));
        return claimed;
    }

    @Override
    @Transactional
    public boolean finishIngestJob(IngestJob job, String embeddingModel, List<IndexedChunk> chunks, List<RuleInput> rules) {
        int changed = jdbc.sql("""
                UPDATE document_version SET ingest_status = 'READY', lease_token = NULL, lease_until = NULL,
                    chunk_count = :count, error_code = NULL, prepared_blocks = NULL, updated_at = now()
                WHERE id = :id AND ingest_status = 'PROCESSING' AND lease_token = :token AND lease_until > now()
                """).param("id", job.versionId()).param("token", job.leaseToken()).param("count", chunks.size()).update();
        if (changed == 0) {
            return false;
        }
        for (IndexedChunk chunk : chunks) {
            var anchor = chunk.anchor();
            jdbc.sql("""
                    INSERT INTO chunk (id,version_id,space_id,ordinal,content,page_number,section,line_start,
                        line_end,paragraph_number,embedding_model_key,embedding,search_vector,extraction,ocr_confidence,anchor_region)
                    VALUES (:id,:version,:space,:ordinal,:content,:page,:section,:lineStart,:lineEnd,:paragraph,
                        :model,CAST(:embedding AS vector),to_tsvector('simple'::regconfig,:terms),
                        :extraction,:confidence,CAST(:region AS integer[]))
                    """).param("id", chunk.id()).param("version", job.versionId()).param("space", job.spaceId())
                    .param("ordinal", chunk.ordinal()).param("content", chunk.content()).param("page", anchor.pageNumber())
                    .param("section", anchor.section()).param("lineStart", anchor.lineStart()).param("lineEnd", anchor.lineEnd())
                    .param("paragraph", anchor.paragraphNumber()).param("model", embeddingModel)
                    .param("embedding", PgVector.literal(chunk.embedding())).param("terms", chunk.searchTerms())
                    .param("extraction", anchor.extraction()).param("confidence", anchor.confidence())
                    .param("region", anchor.region() == null ? null : regionLiteral(anchor.region())).update();
        }
        for (RuleInput input : rules) {
            saveCandidate(job.versionId(), job.spaceId(), input);
        }
        event(job.versionId(), "INDEX_READY", null);
        return true;
    }

    private static String regionLiteral(Region region) {
        return "{%d,%d,%d,%d,%d,%d}".formatted(region.x(), region.y(), region.width(), region.height(),
                region.imageWidth(), region.imageHeight());
    }

    @Override
    @Transactional
    public void failIngestJob(IngestJob job, String code, boolean retryable) {
        boolean retry = retryable && job.attemptCount() < 3;
        int changed = jdbc.sql("""
                UPDATE document_version SET ingest_status = :status, lease_token = NULL, lease_until = NULL,
                    error_code = :code, updated_at = now(), next_attempt_at = now() + interval '2 seconds'
                WHERE id = :id AND ingest_status = 'PROCESSING' AND lease_token = :token
                """).param("status", retry ? "UPLOADED" : "FAILED").param("code", code)
                .param("id", job.versionId()).param("token", job.leaseToken()).update();
        if (changed == 1) {
            event(job.versionId(), retry ? "INDEX_RETRY" : "INDEX_FAILED", code);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public VersionDetails version(String subject, UUID documentId, UUID versionId) {
        var row = access.version(subject, documentId, versionId, false);
        if (!row.space().canEdit()) {
            return new VersionDetails(row.view(), List.of(), List.of());
        }
        var rules = jdbc.sql(CANDIDATES + " WHERE rv.source_version_id = :version ORDER BY rd.rule_key,rv.amount,rv.id")
                .param("version", versionId).query(JdbcKnowledgeCatalog::mapCandidate).list();
        var events = jdbc.sql("""
                SELECT seq,event_type,detail_code,created_at FROM document_ingest_event
                WHERE version_id = :version ORDER BY seq
                """).param("version", versionId).query((rs, i) -> new VersionEvent(rs.getLong("seq"),
                    rs.getString("event_type"), rs.getString("detail_code"),
                    rs.getObject("created_at", OffsetDateTime.class))).list();
        return new VersionDetails(row.view(), rules, events);
    }

    @Override
    public List<VersionView> versions(String subject, UUID documentId) {
        return access.versions(subject, documentId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ChunkView> chunks(String subject, UUID documentId, UUID versionId) {
        access.version(subject, documentId, versionId, false);
        return jdbc.sql("""
                SELECT * FROM chunk WHERE version_id = :version ORDER BY ordinal
                """).param("version", versionId).query((rs, row) ->
                new ChunkView(rs.getObject("id", UUID.class), rs.getInt("ordinal"), rs.getString("content"),
                        JdbcAccess.anchor(rs), rs.getString("embedding_model_key"))).list();
    }

    @Override
    public StoredFile file(String subject, UUID documentId, UUID versionId) {
        var row = access.version(subject, documentId, versionId, false);
        if (List.of("STAGING", "FAILED").contains(row.view().ingestStatus())) {
            throw KnowledgeException.notFound();
        }
        return new StoredFile(row.objectKey(), row.view().originalFilename(), row.view().mediaType(), row.view().byteSize());
    }

    @Override
    @Transactional
    public VersionView submit(String subject, UUID documentId, UUID versionId) {
        var row = access.version(subject, documentId, versionId, true);
        row.space().requireEdit();
        if ("PENDING".equals(row.view().reviewStatus())) {
            return row.view();
        }
        if (!"READY".equals(row.view().ingestStatus()) || !"DRAFT".equals(row.view().reviewStatus())) {
            throw new KnowledgeException(CONFLICT, "Only a ready draft can be submitted.");
        }
        changeReview(versionId, "PENDING");
        event(versionId, "REVIEW_SUBMITTED", null);
        return access.version(subject, documentId, versionId, false).view();
    }

    @Override
    @Transactional
    public VersionView reject(String subject, UUID documentId, UUID versionId) {
        var row = access.version(subject, documentId, versionId, true);
        row.space().requirePublish();
        if ("REJECTED".equals(row.view().reviewStatus())) {
            return row.view();
        }
        if (!"PENDING".equals(row.view().reviewStatus())) {
            throw new KnowledgeException(CONFLICT, "Only a submitted version can be rejected.");
        }
        changeReview(versionId, "REJECTED");
        jdbc.sql("UPDATE rule_version SET review_status = 'REJECTED' WHERE source_version_id = :version")
                .param("version", versionId).update();
        event(versionId, "REVIEW_REJECTED", null);
        return access.version(subject, documentId, versionId, false).view();
    }

    @Override
    @Transactional
    public RuleCandidate proposeRule(String subject, UUID documentId, UUID versionId, RuleInput input) {
        var row = access.version(subject, documentId, versionId, true);
        row.space().requireEdit();
        if (!"READY".equals(row.view().ingestStatus()) || !List.of("DRAFT", "PENDING").contains(row.view().reviewStatus())) {
            throw new KnowledgeException(CONFLICT, "Rules can be proposed for ready drafts and submitted versions.");
        }
        validateRule(input);
        if (input.allowGlobalFallback()) {
            row.space().requirePublish();
            if (!"PROJECT".equals(row.space().scope())) {
                throw new KnowledgeException(INVALID_REQUEST, "Global fallback is a project rule setting.");
            }
        }
        boolean belongs = jdbc.sql("SELECT EXISTS (SELECT 1 FROM chunk WHERE id = :chunk AND version_id = :version)")
                .param("chunk", input.sourceChunkId()).param("version", versionId).query(Boolean.class).single();
        if (!belongs) {
            throw KnowledgeException.notFound();
        }
        return saveCandidate(versionId, row.space().id(), input);
    }

    @Override
    public PublicationView publish(String subject, UUID documentId, UUID versionId, PublicationCommand command) {
        return publications.publish(subject, documentId, versionId, command);
    }

    @Override
    public long currentRevision(String subject) {
        return jdbc.sql("""
                SELECT h.revision FROM knowledge_head h, app_user a
                WHERE h.singleton AND a.login_subject = :subject AND a.enabled
                """).param("subject", subject).query(Long.class).optional().orElseThrow(KnowledgeException::notFound);
    }

    @Override
    public List<SpaceView> visibleSpaces(String subject) {
        return access.visibleSpaces(subject);
    }

    @Override
    public DocumentPage documents(String subject, String projectKey, String title, int page, int size) {
        if (page < 0 || size < 1 || size > 100 || (title != null && (title.length() > 240 || title.indexOf('\0') >= 0))) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid document list filters.");
        }
        return access.documents(subject, projectKey, title == null ? "" : title.strip(), page, size);
    }

    @Override
    @Transactional
    public SpaceView createProject(String subject, String projectKey, String displayName) {
        var global = access.space(subject, null);
        global.requirePublish();
        String name = projectName(displayName);
        if (projectKey == null || !projectKey.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
                || "GLOBAL".equalsIgnoreCase(projectKey)) {
            throw new KnowledgeException(INVALID_REQUEST, "Use a project key of 1–64 letters, digits, hyphens or underscores.");
        }
        var id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO knowledge_space (id,scope,project_key,display_name) VALUES (:id,'PROJECT',:key,:name)
                ON CONFLICT (project_key) DO NOTHING
                """).param("id", id).param("key", projectKey).param("name", name).update();
        if (inserted != 1) {
            throw new KnowledgeException(CONFLICT, "The project key is already in use.");
        }
        jdbc.sql("INSERT INTO project_member (space_id,user_id,role) VALUES (:space,:actor,'OWNER')")
                .param("space", id).param("actor", global.actorId()).update();
        return new SpaceView(id, "PROJECT", projectKey, name, true, true);
    }

    @Override
    @Transactional
    public SpaceView renameProject(String subject, String projectKey, String displayName) {
        var space = requireProjectOwner(subject, projectKey);
        String name = projectName(displayName);
        jdbc.sql("UPDATE knowledge_space SET display_name=:name WHERE id=:id")
                .param("name", name).param("id", space.id()).update();
        return projectView(subject, projectKey);
    }

    @Override
    @Transactional
    public SpaceView configureRouting(String subject, String projectKey, RoutingHints routing) {
        var space = requireProjectOwner(subject, projectKey);
        var profile = new RoutingHints(
                routingValues(routing.aliases(), 24, value -> value.length() <= 60
                        && value.codePoints().filter(Character::isLetterOrDigit).count() >= 2
                        && value.codePoints().noneMatch(Character::isISOControl)),
                routingValues(routing.identifierPrefixes(), 24,
                        value -> value.matches("[A-Z][A-Z0-9]{1,23}[-_]")),
                routingValues(routing.identifiers(), 100,
                        value -> value.matches("[A-Z][A-Z0-9]{0,23}[-_][A-Z0-9]{1,24}(?:[-_][A-Z0-9]{1,24})?")));
        jdbc.sql("UPDATE knowledge_space SET routing_hints=CAST(:routing AS jsonb) WHERE id=:id")
                .param("routing", json.write(profile)).param("id", space.id()).update();
        return projectView(subject, projectKey);
    }

    private SpaceView projectView(String subject, String projectKey) {
        return access.visibleSpaces(subject).stream().filter(view -> projectKey.equals(view.projectKey()))
                .findFirst().orElseThrow(KnowledgeException::notFound);
    }

    private static List<String> routingValues(List<String> values, int limit, Predicate<String> valid) {
        if (values.size() > limit) throw new KnowledgeException(INVALID_REQUEST, "Too many routing hints.");
        var normalized = values.stream().map(value -> Normalizer.normalize(value.strip(), Normalizer.Form.NFKC)
                .toUpperCase(Locale.ROOT)).distinct().toList();
        if (!normalized.stream().allMatch(valid)) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid project alias, identifier prefix, or identifier.");
        }
        return normalized;
    }

    private static String projectName(String name) {
        if (name == null || name.isBlank() || name.length() > 120 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new KnowledgeException(INVALID_REQUEST, "Use a single-line project name of 1–120 characters.");
        }
        return name.strip();
    }

    @Override
    public List<MemberView> members(String subject, String projectKey) {
        return jdbc.sql("""
                SELECT a.login_subject,a.display_name,pm.role,(a.enabled AND pm.enabled) AS enabled
                FROM project_member pm JOIN app_user a ON a.id = pm.user_id
                WHERE pm.space_id = :space ORDER BY a.login_subject
                """).param("space", requireProjectOwner(subject, projectKey).id())
                .query(JdbcKnowledgeCatalog::mapMember).list();
    }

    @Override
    @Transactional
    public MemberView putMember(String subject, String projectKey, String member, ProjectRole role, boolean enabled) {
        UUID space = requireProjectOwner(subject, projectKey).id();
        jdbc.sql("SELECT id FROM knowledge_space WHERE id = :id FOR UPDATE")
                .param("id", space).query(UUID.class).single();
        requireProjectOwner(subject, projectKey);
        var target = jdbc.sql("SELECT id,display_name,enabled FROM app_user WHERE login_subject = :subject")
                .param("subject", member).query((rs, row) -> new MemberAccount(rs.getObject("id", UUID.class),
                        rs.getString("display_name"), rs.getBoolean("enabled"))).optional().orElseThrow(KnowledgeException::notFound);
        if (enabled && !target.enabled()) {
            throw new KnowledgeException(CONFLICT, "A disabled account cannot be enabled in a project.");
        }
        if (!enabled || role != ProjectRole.OWNER) {
            boolean ownerRemains = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM project_member pm JOIN app_user a ON a.id = pm.user_id
                        WHERE pm.space_id = :space AND pm.user_id <> :target AND pm.role = 'OWNER'
                            AND pm.enabled AND a.enabled)
                    """).param("space", space).param("target", target.id()).query(Boolean.class).single();
            if (!ownerRemains) {
                boolean targetIsOwner = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM project_member
                            WHERE space_id = :space AND user_id = :target AND role = 'OWNER' AND enabled)
                        """).param("space", space).param("target", target.id()).query(Boolean.class).single();
                if (targetIsOwner) {
                    throw new KnowledgeException(CONFLICT, "A project must keep an enabled owner.");
                }
            }
        }
        jdbc.sql("""
                INSERT INTO project_member (space_id,user_id,role,enabled) VALUES (:space,:target,:role,:enabled)
                ON CONFLICT (space_id,user_id) DO UPDATE SET role = EXCLUDED.role,enabled = EXCLUDED.enabled
                """).param("space", space).param("target", target.id()).param("role", role.name())
                .param("enabled", enabled).update();
        return new MemberView(member, target.displayName(), role, enabled);
    }

    private JdbcAccess.Space requireProjectOwner(String subject, String projectKey) {
        var space = access.space(subject, projectKey);
        if (!"PROJECT".equals(space.scope())) {
            throw KnowledgeException.notFound();
        }
        space.requirePublish();
        return space;
    }

    private static MemberView mapMember(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new MemberView(rs.getString("login_subject"), rs.getString("display_name"),
                ProjectRole.valueOf(rs.getString("role")), rs.getBoolean("enabled"));
    }

    private RuleCandidate saveCandidate(UUID versionId, UUID spaceId, RuleInput rule) {
        jdbc.sql("""
                INSERT INTO rule_definition (id,space_id,rule_key,unit,allow_global_fallback)
                VALUES (:id,:space,:key,:unit,:fallback) ON CONFLICT (space_id,rule_key) DO NOTHING
                """).param("id", UUID.randomUUID()).param("space", spaceId).param("key", rule.ruleKey())
                .param("unit", rule.unit()).param("fallback", rule.allowGlobalFallback()).update();
        UUID definition = jdbc.sql("""
                SELECT id FROM rule_definition WHERE space_id = :space AND rule_key = :key AND unit = :unit
                """).param("space", spaceId).param("key", rule.ruleKey()).param("unit", rule.unit())
                .query(UUID.class).optional().orElseThrow(() -> new KnowledgeException(CONFLICT,
                        "Rule unit does not match the registered rule definition."));
        if (rule.allowGlobalFallback()) {
            jdbc.sql("UPDATE rule_definition SET allow_global_fallback = true WHERE id = :definition")
                    .param("definition", definition).update();
        }
        jdbc.sql("""
                INSERT INTO rule_version (id,rule_definition_id,space_id,source_version_id,source_chunk_id,amount,unit,evidence_role)
                VALUES (:id,:definition,:space,:version,:chunk,:amount,:unit,:role)
                ON CONFLICT (source_version_id,rule_definition_id,amount) DO NOTHING
                """).param("id", UUID.randomUUID()).param("definition", definition).param("space", spaceId)
                .param("version", versionId).param("chunk", rule.sourceChunkId()).param("amount", rule.amount())
                .param("unit", rule.unit()).param("role", rule.evidenceRole().name()).update();
        return jdbc.sql(CANDIDATES + " WHERE rv.source_version_id = :version AND rd.id = :definition AND rv.amount = :amount")
                .param("version", versionId).param("definition", definition).param("amount", rule.amount())
                .query(JdbcKnowledgeCatalog::mapCandidate).single();
    }

    private static final String CANDIDATES = """
            SELECT rv.id,rd.rule_key,rv.amount,rv.unit,rv.source_chunk_id,rv.review_status,rv.evidence_role FROM rule_version rv
            JOIN rule_definition rd ON rd.id = rv.rule_definition_id
            """;

    private static RuleCandidate mapCandidate(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new RuleCandidate(rs.getObject("id", UUID.class), rs.getString("rule_key"),
                rs.getBigDecimal("amount"), rs.getString("unit"), rs.getObject("source_chunk_id", UUID.class),
                rs.getString("review_status"), RuleEvidenceRole.valueOf(rs.getString("evidence_role")));
    }

    private static void validateRule(RuleInput input) {
        if (input.ruleKey() == null || !input.ruleKey().matches("[a-z][a-z0-9_]{0,63}")
                || input.unit() == null || !input.unit().matches("[A-Z][A-Z0-9_]{0,23}")
                || input.amount() == null || input.amount().signum() < 0 || input.amount().stripTrailingZeros().scale() > 6
                || input.amount().compareTo(new BigDecimal("1000000000000")) >= 0 || input.sourceChunkId() == null) {
            throw new KnowledgeException(INVALID_REQUEST, "Provide a valid rule key, quantity, unit and source chunk.");
        }
    }

    private void changeReview(UUID version, String status) {
        jdbc.sql("UPDATE document_version SET review_status = :status,updated_at = now() WHERE id = :version")
                .param("version", version).param("status", status).update();
    }

    private void event(UUID version, String type, String code) {
        jdbc.sql("INSERT INTO document_ingest_event (version_id,event_type,detail_code) VALUES (:version,:type,:code)")
                .param("version", version).param("type", type).param("code", code).update();
    }

    private record StoredUpload(UUID documentId, UUID versionId, String fingerprint) {
    }

    private record VersionNumber(UUID id, int number) {
    }

    private record MemberAccount(UUID id, String displayName, boolean enabled) {
    }
}
