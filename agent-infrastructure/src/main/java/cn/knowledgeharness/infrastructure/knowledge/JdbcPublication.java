package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.CONFLICT;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.INVALID_REQUEST;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

@Repository
class JdbcPublication {

    private static final String REQUEST_RANGE =
            "tstzrange(CAST(:startAt AS timestamptz), CAST(:endAt AS timestamptz), '[)')";

    private final JdbcClient jdbc;
    private final JdbcAccess access;
    private final Clock clock;
    private final JdbcKnowledgeFeedback feedback;
    private final JdbcRegressionStore regressions;

    JdbcPublication(JdbcClient jdbc, JdbcAccess access, Clock clock, JdbcKnowledgeFeedback feedback,
                    JdbcRegressionStore regressions) {
        this.jdbc = jdbc;
        this.access = access;
        this.clock = clock;
        this.feedback = feedback;
        this.regressions = regressions;
    }

    @Transactional
    public PublicationView publish(String subject, UUID documentId, UUID versionId, PublicationCommand command) {
        long head = jdbc.sql("SELECT revision FROM knowledge_head WHERE singleton FOR UPDATE").query(Long.class).single();
        var row = access.version(subject, documentId, versionId, true);
        row.space().requirePublish();
        String operation = command.archive() ? "ARCHIVE" : "PUBLISH";
        var selected = command.ruleVersionIds().stream().distinct().sorted().toList();
        var feedbackIds = command.feedbackIds().stream().distinct().sorted().toList();
        if (command.archive() && !feedbackIds.isEmpty()) {
            throw new KnowledgeException(INVALID_REQUEST, "Resolve feedback by publishing an approved version.");
        }
        String fingerprint = operation + "|" + command.expectedRevision() + "|" + command.effectiveFrom()
                + "|" + command.effectiveTo() + "|" + selected + (feedbackIds.isEmpty() ? "" : "|" + feedbackIds);
        var prior = jdbc.sql("""
                SELECT revision,version_id,lower(effective_range) AS from_at,upper(effective_range) AS to_at,operation
                FROM knowledge_publication WHERE version_id = :version AND request_fingerprint = :fingerprint
                """).param("version", versionId).param("fingerprint", fingerprint)
                .query((rs, rowNum) -> new PublicationView(rs.getLong("revision"), rs.getObject("version_id", UUID.class),
                        rs.getObject("from_at", OffsetDateTime.class), rs.getObject("to_at", OffsetDateTime.class),
                        rs.getString("operation"))).optional();
        if (prior.isPresent()) {
            return prior.get();
        }
        if (head != command.expectedRevision()) {
            throw new KnowledgeException(CONFLICT, "Knowledge revision changed. Refresh it before publishing.");
        }
        Window window = window(command);
        List<SelectedRule> rules = List.of();
        if (command.archive()) {
            requireArchivable(row.view(), selected, window);
        } else {
            if (!"READY".equals(row.view().ingestStatus())
                    || !List.of("PENDING", "APPROVED").contains(row.view().reviewStatus())) {
                throw new KnowledgeException(CONFLICT, "Submit an indexed version before publishing.");
            }
            rules = selectedRules(row.view(), selected);
        }

        long revision = head + 1;
        UUID space = row.space().id();
        window(statement("""
                INSERT INTO knowledge_publication (revision,previous_revision,version_id,approved_by,
                    operation,effective_range,request_fingerprint)
                VALUES (:revision,:previous,:version,:actor,:operation,%s,:fingerprint)
                """).param("revision", revision).param("previous", head).param("version", versionId)
                .param("actor", row.space().actorId()).param("operation", operation)
                .param("fingerprint", fingerprint), window).update();
        clipDocuments(documentId, versionId, revision, window, command.archive());
        clipRules(documentId, versionId, revision, window, rules, command.archive());
        if (!command.archive()) {
            window(statement("""
                    INSERT INTO document_release (document_id,version_id,space_id,effective_range,introduced_revision)
                    VALUES (:document,:version,:space,%s,:revision)
                    """).param("document", documentId).param("version", versionId).param("space", space)
                    .param("revision", revision), window).update();
            for (SelectedRule rule : rules) {
                window(statement("""
                        INSERT INTO rule_release (rule_definition_id,rule_version_id,space_id,effective_range,introduced_revision)
                        VALUES (:definition,:version,:space,%s,:revision)
                        """).param("definition", rule.definitionId()).param("version", rule.versionId())
                        .param("space", space).param("revision", revision), window).update();
                jdbc.sql("UPDATE rule_version SET review_status = 'APPROVED' WHERE id = :id")
                        .param("id", rule.versionId()).update();
            }
            jdbc.sql("UPDATE document_version SET review_status = 'APPROVED',updated_at = now() WHERE id = :id")
                    .param("id", versionId).update();
        }
        jdbc.sql("UPDATE knowledge_head SET revision = :revision WHERE singleton")
                .param("revision", revision).update();
        jdbc.sql("INSERT INTO document_ingest_event(version_id,event_type) VALUES (:version,:type)")
                .param("version", versionId).param("type", command.archive() ? "VERSION_ARCHIVED" : "VERSION_PUBLISHED").update();
        feedback.resolve(space, feedbackIds, revision);
        regressions.schedule(documentId, versionId, revision, window.from(), command.archive());
        return new PublicationView(revision, versionId, window.from(), window.to(), operation);
    }

    private void requireArchivable(VersionView version, List<UUID> selected, Window window) {
        if (!selected.isEmpty()) {
            throw new KnowledgeException(INVALID_REQUEST, "An archive request cannot select rules to publish.");
        }
        boolean overlaps = window(statement("""
                SELECT EXISTS (SELECT 1 FROM document_release
                    WHERE version_id = :version AND retired_revision IS NULL AND effective_range && %s)
                """).param("version", version.versionId()), window).query(Boolean.class).single();
        if (!overlaps) {
            throw new KnowledgeException(CONFLICT, "The version has no publication overlapping the requested window.");
        }
    }

    private List<SelectedRule> selectedRules(VersionView version, List<UUID> selected) {
        if (selected.isEmpty()) {
            return List.of();
        }
        var source = version.sourceMetadata();
        if (version.authority() != Authority.OFFICIAL_POLICY || (source != null
                && List.of(SourceRole.PLAN, SourceRole.PROPOSAL, SourceRole.OBSERVATION).contains(source.role()))) {
            throw new KnowledgeException(CONFLICT, "Formal rules need an official policy source.");
        }
        var rules = jdbc.sql("""
                SELECT id,rule_definition_id FROM rule_version
                WHERE source_version_id = :source AND id IN (:ids) AND review_status IN ('PENDING','APPROVED')
                  AND evidence_role = 'PROPOSED'
                """).param("source", version.versionId()).param("ids", selected).query((rs, row) ->
                new SelectedRule(rs.getObject("id", UUID.class), rs.getObject("rule_definition_id", UUID.class))).list();
        if (rules.size() != selected.size() || rules.stream().map(SelectedRule::definitionId).distinct().count() != rules.size()) {
            throw new KnowledgeException(CONFLICT, "Select at most one eligible candidate per rule from this version.");
        }
        return rules;
    }

    private void clipDocuments(UUID document, UUID version, long revision, Window window, boolean archive) {
        String target = archive ? " AND version_id = :version" : "";
        var query = statement("""
                WITH retired AS (
                    UPDATE document_release SET retired_revision = :revision
                    WHERE document_id = :document AND retired_revision IS NULL AND effective_range && %s
                    """ + target + """
                    RETURNING document_id,version_id,space_id,effective_range
                )
                INSERT INTO document_release(document_id,version_id,space_id,effective_range,introduced_revision)
                SELECT document_id,version_id,space_id,t.remaining,:revision
                FROM retired CROSS JOIN LATERAL unnest(tstzmultirange(effective_range) - tstzmultirange(%s)) AS t(remaining)
                """).param("revision", revision).param("document", document);
        if (archive) {
            query.param("version", version);
        }
        window(query, window).update();
    }

    private void clipRules(UUID document, UUID version, long revision, Window window,
                           List<SelectedRule> rules, boolean archive) {
        String source = archive
                ? "r.rule_version_id IN (SELECT id FROM rule_version WHERE source_version_id = :version)"
                : """
                  r.rule_version_id IN (SELECT rv.id FROM rule_version rv JOIN document_version dv
                      ON dv.id = rv.source_version_id WHERE dv.document_id = :document)
                  """;
        String selected = rules.isEmpty() ? "" : " OR r.rule_definition_id IN (:definitions)";
        var query = statement("""
                WITH retired AS (
                    UPDATE rule_release r SET retired_revision = :revision
                    WHERE r.retired_revision IS NULL AND r.effective_range && %s AND (
                """ + source + selected + """
                    )
                    RETURNING rule_definition_id,rule_version_id,space_id,effective_range
                )
                INSERT INTO rule_release(rule_definition_id,rule_version_id,space_id,effective_range,introduced_revision)
                SELECT rule_definition_id,rule_version_id,space_id,t.remaining,:revision
                FROM retired CROSS JOIN LATERAL unnest(tstzmultirange(effective_range) - tstzmultirange(%s)) AS t(remaining)
                """).param("revision", revision);
        if (archive) {
            query.param("version", version);
        } else {
            query.param("document", document);
        }
        if (!rules.isEmpty()) {
            query.param("definitions", rules.stream().map(SelectedRule::definitionId).toList());
        }
        window(query, window).update();
    }

    private JdbcClient.StatementSpec statement(String sql) {
        return jdbc.sql(sql.replace("%s", REQUEST_RANGE));
    }

    private static JdbcClient.StatementSpec window(JdbcClient.StatementSpec statement, Window window) {
        return statement.param("startAt", window.from()).param("endAt", window.to());
    }

    private Window window(PublicationCommand command) {
        OffsetDateTime from = command.effectiveFrom() == null ? OffsetDateTime.now(clock) : command.effectiveFrom();
        from = from.truncatedTo(ChronoUnit.MICROS);
        OffsetDateTime to = command.effectiveTo() == null ? null : command.effectiveTo().truncatedTo(ChronoUnit.MICROS);
        if (to != null && !to.isAfter(from)) {
            throw new KnowledgeException(INVALID_REQUEST, "effectiveTo must be later than effectiveFrom.");
        }
        return new Window(from, to);
    }

    private record Window(OffsetDateTime from, OffsetDateTime to) {
    }

    private record SelectedRule(UUID versionId, UUID definitionId) {
    }
}
