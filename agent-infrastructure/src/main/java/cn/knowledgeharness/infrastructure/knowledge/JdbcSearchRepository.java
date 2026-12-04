package cn.knowledgeharness.infrastructure.knowledge;

import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SourceMetadata;
import cn.knowledgeharness.knowledge.catalog.KnowledgeModel.SourceRole;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import cn.knowledgeharness.retrieval.SearchRepository;
import static cn.knowledgeharness.retrieval.SearchModel.*;

@Repository
class JdbcSearchRepository implements SearchRepository {

    private static final Pattern LEGACY_URL = Pattern.compile("(?m)^原始出处 .+? · (https://[^\\s<>]+)$");

    private static final String PERMITTED = "WITH permitted AS MATERIALIZED (" + JdbcAccess.VISIBLE_SPACES + """
            AND (s.scope = 'GLOBAL' OR s.project_key = CAST(:project AS text))
            )
            """;

    private static final String EVIDENCE_COLUMNS = """
            c.id AS chunk_id,v.document_id,v.id AS version_id,v.version_no,v.space_id,ps.scope,ps.project_key,
            v.title,v.original_filename,c.content,c.page_number,c.section,c.line_start,c.line_end,c.paragraph_number,
            c.extraction,c.ocr_confidence,c.anchor_region,
            v.authority,lower(dr.effective_range) AS effective_from,upper(dr.effective_range) AS effective_to,
            v.source_url,v.source_locator,v.source_role,
            CASE WHEN v.source_role IS NULL THEN (SELECT string_agg(note.content, E'\\n' ORDER BY note.ordinal) FROM chunk note
               WHERE note.version_id = v.id AND note.ordinal <= 12 AND length(note.content) <= 350
                 AND (note.content LIKE '资料类型 %' OR note.content LIKE '原始出处 %'
                      OR note.content LIKE '原文定位 %')) END AS source_note
            """;

    private static final String ACTIVE_DOCUMENT = """
            dr.introduced_revision <= :revision
            AND (dr.retired_revision IS NULL OR dr.retired_revision > :revision)
            AND dr.effective_range @> CAST(:asOf AS timestamptz)
            """;

    private static final String ALLOWED_RULE_SPACE = """
            AND (ps.scope = 'PROJECT' OR CAST(:project AS text) IS NULL OR EXISTS (
                SELECT 1 FROM rule_definition local_def JOIN permitted target ON target.space_id = local_def.space_id
                WHERE target.project_key = CAST(:project AS text) AND local_def.rule_key = rd.rule_key
                  AND local_def.unit = rd.unit AND local_def.allow_global_fallback
            ))
            """;

    private static final String CHUNK_QUERY = """
            FROM document_release dr
            JOIN permitted ps ON ps.space_id = dr.space_id
            JOIN document_version v ON v.id = dr.version_id
            JOIN chunk c ON c.version_id = dr.version_id
            WHERE
            """ + ACTIVE_DOCUMENT;

    private static final String BODY_CHUNKS = """
            AND (c.content NOT LIKE '#%' OR strpos(c.content, E'\\n') > 0)
            AND (v.source_role IS NOT NULL OR (c.content NOT LIKE '原始出处 %' AND c.content NOT LIKE '原文定位 %'
            AND c.content NOT LIKE '资料类型 %' AND c.content NOT LIKE '%一手公开资料中文摘要。'
            AND c.content !~ '^[^0-9]{1,35} (19|20)[0-9]{2}(-[0-9]{2}){0,2}。$'))
            """;

    private final JdbcClient jdbc;
    private final JdbcAccess access;

    JdbcSearchRepository(JdbcClient jdbc, JdbcAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    @Override
    public void requireVisibleScope(String subject, String projectKey) {
        access.space(subject, projectKey);
    }

    @Override
    public List<SearchHit> keyword(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                   String terms, int limit) {
        return rankedKeyword(subject, projectKey, revision, asOf, terms, limit,
                "plainto_tsquery('simple'::regconfig,:terms)", false);
    }

    @Override
    public List<SearchHit> keywordAny(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                      String terms, int limit) {
        return rankedKeyword(subject, projectKey, revision, asOf, terms, limit, """
                to_tsquery('simple'::regconfig, (SELECT string_agg(term::text, ' | ')
                  FROM unnest(string_to_array(:terms, ' ')) token
                  CROSS JOIN LATERAL plainto_tsquery('simple'::regconfig, token) term
                  WHERE numnode(term) > 0))
                """, true);
    }

    private List<SearchHit> rankedKeyword(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                           String terms, int limit, String tsquery, boolean bodyOnly) {
        return statement(PERMITTED + " SELECT " + EVIDENCE_COLUMNS
                        + ", ts_rank_cd(c.search_vector," + tsquery + ") AS score " + CHUNK_QUERY
                        + (bodyOnly ? BODY_CHUNKS : "")
                        + " AND c.search_vector @@ " + tsquery + " ORDER BY score DESC,c.id LIMIT :limit",
                subject, projectKey, revision, asOf)
                .param("terms", terms).param("limit", limit).query(JdbcSearchRepository::hit).list();
    }

    @Override
    public List<Evidence> activeEvidence(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                         Set<UUID> chunks) {
        return statement(PERMITTED + " SELECT " + EVIDENCE_COLUMNS + CHUNK_QUERY + " AND c.id IN (:chunks)",
                subject, projectKey, revision, asOf).param("chunks", chunks)
                .query((rs, row) -> evidence(rs)).list();
    }

    @Override
    public List<Evidence> recordByIdentifier(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                             String identifier, int limit) {
        String match = "(^|[^A-Z0-9_-])" + identifier + "($|[^A-Z0-9_-])";
        return statement(PERMITTED + " SELECT " + EVIDENCE_COLUMNS + CHUNK_QUERY + """
                 AND ps.project_key=:project
                 AND (upper(v.title) ~ :recordMatch OR upper(c.content) ~ :recordMatch)
                 ORDER BY (upper(v.title) ~ :recordMatch) DESC,
                          (upper(c.content) ~ :recordMatch) DESC,v.id,c.ordinal LIMIT :limit
                 """, subject, projectKey, revision, asOf)
                .param("recordMatch", match).param("limit", limit).query((rs, row) -> evidence(rs)).list();
    }

    @Override
    public List<SearchHit> vector(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                  String modelKey, float[] embedding, int limit, boolean bodyOnly) {
        return statement(PERMITTED + " SELECT " + EVIDENCE_COLUMNS
                        + ", 1 - (c.embedding <=> CAST(:vector AS vector)) AS score " + CHUNK_QUERY
                        + (bodyOnly ? BODY_CHUNKS : "")
                        + " AND c.embedding_model_key = :model ORDER BY score DESC,c.id LIMIT :limit",
                subject, projectKey, revision, asOf)
                .param("vector", PgVector.literal(embedding)).param("model", modelKey).param("limit", limit)
                .query(JdbcSearchRepository::hit).list();
    }

    @Override
    public Optional<RuleResult> rule(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                     String ruleKey) {
        return statement(PERMITTED + " SELECT " + EVIDENCE_COLUMNS + """
                        , rv.id AS rule_version_id,rd.rule_key,rv.amount,rv.unit,
                        lower(rr.effective_range) AS rule_from,upper(rr.effective_range) AS rule_to
                        FROM rule_release rr
                        JOIN permitted ps ON ps.space_id = rr.space_id
                        JOIN rule_definition rd ON rd.id = rr.rule_definition_id
                        JOIN rule_version rv ON rv.id = rr.rule_version_id
                        JOIN chunk c ON c.id = rv.source_chunk_id
                        JOIN document_version v ON v.id = rv.source_version_id
                        JOIN document_release dr ON dr.version_id = v.id
                        WHERE rd.rule_key = :key
                          AND rr.introduced_revision <= :revision
                          AND (rr.retired_revision IS NULL OR rr.retired_revision > :revision)
                          AND rr.effective_range @> CAST(:asOf AS timestamptz)
                        AND
                        """ + ACTIVE_DOCUMENT + ALLOWED_RULE_SPACE + """
                        ORDER BY CASE WHEN ps.scope = 'PROJECT' THEN 0 ELSE 1 END LIMIT 1
                        """, subject, projectKey, revision, asOf).param("key", ruleKey)
                .query((rs, row) -> new RuleResult(revision, asOf, rs.getObject("rule_version_id", UUID.class),
                        rs.getString("rule_key"), rs.getBigDecimal("amount"), rs.getString("unit"),
                        rs.getObject("rule_from", OffsetDateTime.class), rs.getObject("rule_to", OffsetDateTime.class),
                        projectKey != null && "GLOBAL".equals(rs.getString("scope")), evidence(rs))).optional();
    }

    @Override
    public List<RuleOption> ruleOptions(String subject, String projectKey, long revision, OffsetDateTime asOf) {
        // Use only released evidence. An expired, previously known key can still route to RULE_MISSING.
        return statement(PERMITTED + """
                SELECT rule_key,title,excerpt FROM (
                  SELECT DISTINCT ON (rd.rule_key) rd.rule_key,v.title,left(c.content,420) AS excerpt,
                      rr.effective_range @> CAST(:asOf AS timestamptz) AS current_rule
                  FROM rule_release rr
                  JOIN permitted ps ON ps.space_id=rr.space_id
                  JOIN rule_definition rd ON rd.id=rr.rule_definition_id
                  JOIN rule_version rv ON rv.id=rr.rule_version_id
                  JOIN chunk c ON c.id=rv.source_chunk_id
                  JOIN document_version v ON v.id=rv.source_version_id
                  WHERE rr.introduced_revision<=:revision AND (rr.retired_revision IS NULL OR rr.retired_revision>:revision)
                    AND lower(rr.effective_range)<=CAST(:asOf AS timestamptz)
                    AND EXISTS (
                        SELECT 1 FROM document_release dr WHERE dr.version_id=v.id
                        AND dr.introduced_revision<=:revision AND (dr.retired_revision IS NULL OR dr.retired_revision>:revision)
                        AND dr.effective_range && rr.effective_range
                    )
                """ + ALLOWED_RULE_SPACE + """
                  ORDER BY rd.rule_key,current_rule DESC,CASE WHEN ps.scope='PROJECT' THEN 0 ELSE 1 END,
                           lower(rr.effective_range) DESC,rr.rule_version_id
                ) options ORDER BY current_rule DESC,rule_key LIMIT 24
                """, subject, projectKey, revision, asOf)
                .query((rs, row) -> new RuleOption(rs.getString("rule_key"), rs.getString("title"), rs.getString("excerpt")))
                .list();
    }

    @Override
    public List<RuleObservation> ruleObservations(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                                  String ruleKey) {
        return statement(PERMITTED + " SELECT " + EVIDENCE_COLUMNS + """
                        , rv.amount,rv.unit
                        FROM rule_version rv JOIN permitted ps ON ps.space_id = rv.space_id
                        JOIN rule_definition rd ON rd.id = rv.rule_definition_id
                        JOIN chunk c ON c.id = rv.source_chunk_id
                        JOIN document_version v ON v.id = rv.source_version_id
                        JOIN document_release dr ON dr.version_id = v.id
                        WHERE rd.rule_key = :key AND rv.evidence_role = 'OBSERVED' AND rv.review_status <> 'REJECTED'
                          AND ps.project_key IS NOT DISTINCT FROM CAST(:project AS text)
                          AND
                        """ + ACTIVE_DOCUMENT + " ORDER BY rv.created_at DESC,rv.id LIMIT 12",
                subject, projectKey, revision, asOf).param("key", ruleKey)
                .query((rs, row) -> new RuleObservation(rs.getBigDecimal("amount"), rs.getString("unit"), evidence(rs)))
                .list();
    }

    private JdbcClient.StatementSpec statement(String sql, String subject, String projectKey,
                                               long revision, OffsetDateTime asOf) {
        return jdbc.sql(sql).param("subject", subject).param("project", projectKey)
                .param("revision", revision).param("asOf", asOf);
    }

    private static SearchHit hit(ResultSet rs, int row) throws SQLException {
        return new SearchHit(evidence(rs), rs.getDouble("score"));
    }

    private static Evidence evidence(ResultSet rs) throws SQLException {
        UUID doc = rs.getObject("document_id", UUID.class);
        UUID version = rs.getObject("version_id", UUID.class);
        var note = rs.getString("source_note");
        var metadata = JdbcAccess.sourceMetadata(rs);
        return new Evidence(rs.getObject("chunk_id", UUID.class), doc, version, rs.getInt("version_no"),
                rs.getObject("space_id", UUID.class), rs.getString("scope"), rs.getString("project_key"),
                rs.getString("title"), rs.getString("original_filename"), rs.getString("content"),
                JdbcAccess.anchor(rs), rs.getString("authority"), "ACTIVE",
                rs.getObject("effective_from", OffsetDateTime.class), rs.getObject("effective_to", OffsetDateTime.class),
                "/api/documents/" + doc + "/versions/" + version + "/file", note,
                metadata == null ? legacyMetadata(note) : metadata);
    }

    private static SourceMetadata legacyMetadata(String note) {
        if (note == null) {
            return null;
        }
        var type = note.lines().filter(line -> line.startsWith("资料类型 ")).findFirst().orElse("");
        var role = type.endsWith("· 上线前计划。") ? SourceRole.PLAN
                : type.endsWith("· 建议。") ? SourceRole.PROPOSAL : SourceRole.REFERENCE;
        var locator = note.lines().filter(line -> line.startsWith("原文定位 ")).findFirst().orElse(null);
        var match = LEGACY_URL.matcher(note);
        String url = null;
        if (match.find()) {
            try {
                var parsed = URI.create(match.group(1));
                if (parsed.getHost() != null && parsed.getUserInfo() == null) {
                    url = parsed.toASCIIString();
                }
            } catch (IllegalArgumentException ignored) {
                // Earlier documents could contain free-form metadata. Only expose valid links.
            }
        }
        return new SourceMetadata(url, locator, role);
    }
}
