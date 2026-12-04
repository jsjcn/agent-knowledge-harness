package cn.knowledgeharness;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.util.LinkedMultiValueMap;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"harness.demo.enabled=false", "harness.embedding.mode=mock", "harness.ingest.rule-hints-enabled=true",
                "harness.ingest.rule-hints[0].key=refund_period", "harness.ingest.rule-hints[0].unit=DAY",
                "harness.ingest.rule-hints[0].expression=(?iu)(?:退款期限|refund +period)[ ]*[:：]?[ ]*([0-9]{1,9})[ ]*(?:天|days?)"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIfEnvironmentVariable(named = "HARNESS_INFRA_TEST", matches = "true")
class KnowledgeControlPlaneTest {

    private static final String PASSWORD = "test-fixture-password-only";
    private static final String SEARCH = "/api/knowledge/search?projectKey={project}&query={query}&asOf={date}";
    private static final String RULE = "/api/knowledge/rules/refund_period?projectKey={project}&asOf={date}";

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwordEncoder;

    private TestRestTemplate owner;
    private TestRestTemplate readerA;
    private TestRestTemplate readerB;
    private String projectA;
    private String projectB;
    private String readerAName;

    @BeforeEach
    void provisionActors() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        projectA = "phase2-a-" + suffix;
        projectB = "phase2-b-" + suffix;
        UUID spaceA = space(projectA);
        UUID spaceB = space(projectB);
        String hash = passwordEncoder.encode(PASSWORD);
        String ownerName = "owner-" + suffix;
        readerAName = "reader-a-" + suffix;
        String readerBName = "reader-b-" + suffix;
        UUID ownerId = user(ownerName, hash);
        jdbc.update("UPDATE app_user SET team_role = 'KNOWLEDGE_ADMIN' WHERE id = ?", ownerId);
        member(spaceA, ownerId, "OWNER");
        member(spaceB, ownerId, "OWNER");
        member(spaceA, user(readerAName, hash), "VIEWER");
        member(spaceB, user(readerBName, hash), "VIEWER");
        owner = http.withBasicAuth(ownerName, PASSWORD);
        readerA = http.withBasicAuth(readerAName, PASSWORD);
        readerB = http.withBasicAuth(readerBName, PASSWORD);
    }

    @Test
    void parsesRealPdfAndWordEnforcesPermissionAndSwitchesPublishedVersions() throws Exception {
        assertThat(http.getForEntity("/api/knowledge/revision", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        byte[] original = pdf();
        String uploadKey = UUID.randomUUID().toString();
        var first = upload(projectA, null, "refund.pdf", original, uploadKey);
        assertThat(upload(projectA, null, "refund.pdf", original, uploadKey).get("versionId").asText())
                .isEqualTo(first.get("versionId").asText());
        String v1 = versionPath(first);
        JsonNode draft = waitFor(v1, "READY");
        assertThat(draft.at("/version/reviewStatus").asText()).isEqualTo("DRAFT");
        assertThat(draft.get("events").findValuesAsText("eventType"))
                .containsExactly("UPLOAD_RESERVED", "UPLOAD_STORED", "INDEX_STARTED", "INDEX_READY");
        assertThat(ruleId(draft)).isNotBlank();
        assertThat(get(readerA, v1).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(body(get(readerA, SEARCH, projectA, "Refund period", "2028-01-01")).get("hits")).isEmpty();
        assertThat(get(readerB, SEARCH, projectA, "Refund period", "2028-01-01").getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post(owner, v1 + "/publish", Map.of("expectedRevision", revision())).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        submit(v1);
        assertThat(get(readerA, RULE, projectA, "2028-01-01").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        long expected = revision();
        var publication = Map.of("expectedRevision", expected, "effectiveFrom", "2026-11-01",
                "ruleVersionIds", List.of(ruleId(draft)));
        long publishedRevision = body(post(owner, v1 + "/publish", publication)).get("revision").asLong();
        assertThat(body(post(owner, v1 + "/publish", publication)).get("revision").asLong()).isEqualTo(publishedRevision);
        JsonNode pdfEvidence = assertRule(projectA, readerA, "2028-01-01", 7);
        assertThat(pdfEvidence.at("/evidence/anchor/pageNumber").asInt()).isEqualTo(2);
        assertThat(readerA.getForObject(v1 + "/file", byte[].class)).isEqualTo(original);
        assertThat(get(readerB, v1 + "/file").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        var b = upload(projectB, null, "other.docx", word("Refund period: 30 days."), UUID.randomUUID().toString());
        String otherVersion = versionPath(b);
        var bDraft = waitFor(otherVersion, "READY");
        submit(otherVersion);
        publish(otherVersion, "2026-11-01", ruleId(bDraft));
        assertRule(projectB, readerB, "2028-01-01", 30);

        var second = upload(projectA, first.get("documentId").asText(), "refund-revision.docx",
                word("退款期限：14天。"), UUID.randomUUID().toString());
        assertThat(second.get("previousVersionId").asText()).isEqualTo(first.get("versionId").asText());
        assertThat(second.get("versionNo").asInt()).isEqualTo(2);
        String v2 = versionPath(second);
        JsonNode newerDraft = waitFor(v2, "READY");
        submit(v2);
        assertThat(post(readerA, v1 + "/archive", Map.of("expectedRevision", revision())).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        publish(v2, "2030-12-01", ruleId(newerDraft));

        assertRule(projectA, readerA, "2030-11-30", 7);
        JsonNode wordEvidence = assertRule(projectA, readerA, "2030-12-01", 14);
        assertThat(wordEvidence.at("/evidence/anchor/paragraphNumber").asInt()).isEqualTo(2);
        var keyword = body(get(readerA, SEARCH, projectA, "退款期限", "2030-12-01"));
        assertThat(keyword.at("/hits/0/evidence/versionId").asText()).isEqualTo(second.get("versionId").asText());
        var vector = body(get(readerA, SEARCH + "&mode=VECTOR", projectA, "Refund period", "2028-01-01"));
        assertThat(vector.get("embeddingModel").asText()).startsWith("mock:");
        assertThat(vector.get("hits").findValuesAsText("projectKey")).contains(projectA).doesNotContain(projectB);
        assertThat(vector.get("hits").findValuesAsText("content")).noneMatch(text -> text.contains("30 days"));
        assertThat(body(get(readerA, "/api/knowledge/search?query=Refund+period&asOf=2028-01-01"))
                .get("hits")).isEmpty();

        var archive = Map.of("expectedRevision", revision(), "effectiveFrom", "2031-01-01");
        assertThat(post(owner, v2 + "/archive", archive).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get(readerA, RULE, projectA, "2031-01-01").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertRule(projectA, readerA, "2030-12-15", 14);
        publish(v1, "2031-01-02", ruleId(draft));
        assertRule(projectA, readerA, "2031-01-02", 7);
        assertRule(projectA, readerA, "2030-12-15", 14);
        assertThat(body(get(readerA, "/api/documents/{document}/versions", first.get("documentId").asText()))).hasSize(2);
        assertThat(body(get(readerA, "/api/projects")).findValuesAsText("projectKey"))
                .contains(projectA).doesNotContain(projectB);

        var roleUpdate = new HttpEntity<>(Map.of("role", "VIEWER", "enabled", false));
        var revoked = owner.exchange("/api/projects/{project}/members/{member}", HttpMethod.PUT, roleUpdate,
                JsonNode.class, projectA, readerAName);
        assertThat(body(revoked).get("enabled").asBoolean()).isFalse();
        assertThat(get(readerA, RULE, projectA, "2031-01-02").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get(readerA, v1 + "/file").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void recordsInvalidFilesAndKeepsManualRulesPendingUntilExplicitApproval() throws Exception {
        var invalid = upload(projectA, null, "invalid.pdf", "Not a PDF".getBytes(StandardCharsets.UTF_8),
                UUID.randomUUID().toString());
        JsonNode failed = waitFor(versionPath(invalid), "FAILED");
        assertThat(failed.at("/version/errorCode").asText()).isEqualTo("INVALID_DOCUMENT");
        assertThat(failed.get("events").findValuesAsText("eventType")).contains("INDEX_FAILED");

        var markdown = upload(projectA, null, "policy.md",
                "# 交接流程\n\n常规工单应在 4 小时内交接。\n".getBytes(StandardCharsets.UTF_8),
                UUID.randomUUID().toString());
        String version = versionPath(markdown);
        waitFor(version, "READY");
        JsonNode chunk = body(get(owner, version + "/chunks")).get(1);
        assertThat(chunk.at("/anchor/section").asText()).isEqualTo("交接流程");
        assertThat(chunk.at("/anchor/lineStart").asInt()).isEqualTo(3);
        var rule = body(post(owner, version + "/rules", Map.of("ruleKey", "handoff_window",
                "amount", 4, "unit", "HOUR", "sourceChunkId", chunk.get("chunkId").asText())));
        assertThat(rule.get("reviewStatus").asText()).isEqualTo("PENDING");
        submit(version);
        String query = "/api/knowledge/rules/handoff_window?projectKey={project}&asOf=2028-01-01";
        assertThat(get(readerA, query, projectA).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        publish(version, "2026-11-01", rule.get("ruleVersionId").asText());
        assertThat(body(get(readerA, query, projectA)).get("amount").asInt()).isEqualTo(4);

        var shared = upload(null, null, "shared-handoff.txt", "General handoff window: 9 hours."
                .getBytes(StandardCharsets.UTF_8), UUID.randomUUID().toString());
        String sharedVersion = versionPath(shared);
        waitFor(sharedVersion, "READY");
        var sharedChunk = body(get(owner, sharedVersion + "/chunks")).get(0);
        var sharedRule = body(post(owner, sharedVersion + "/rules", Map.of("ruleKey", "handoff_window",
                "amount", 9, "unit", "HOUR", "sourceChunkId", sharedChunk.get("chunkId").asText())));
        submit(sharedVersion);
        publish(sharedVersion, "2026-11-01", sharedRule.get("ruleVersionId").asText());
        assertThat(body(get(readerB, "/api/knowledge/rules/handoff_window?asOf=2028-01-01"))
                .at("/evidence/scope").asText()).isEqualTo("GLOBAL");
        assertThat(get(readerB, query, projectB).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        var local = upload(projectB, null, "draft-handoff.txt", "Proposed handoff window: 2 hours."
                .getBytes(StandardCharsets.UTF_8), UUID.randomUUID().toString());
        String localVersion = versionPath(local);
        waitFor(localVersion, "READY");
        var localChunk = body(get(owner, localVersion + "/chunks")).get(0);
        body(post(owner, localVersion + "/rules", Map.of("ruleKey", "handoff_window",
                "amount", 2, "unit", "HOUR", "sourceChunkId", localChunk.get("chunkId").asText(),
                "allowGlobalFallback", true)));
        var fallback = body(get(readerB, query, projectB));
        assertThat(fallback.get("globalFallback").asBoolean()).isTrue();
        assertThat(fallback.get("amount").asInt()).isEqualTo(9);
        assertThat(body(get(readerA, query, projectA)).get("amount").asInt()).isEqualTo(4);
    }

    @Test
    void replaysASeparateDomainAndDetectsAnUnapprovedExpectationChange() throws Exception {
        String key = "instrument_sampling_frequency";
        String question = "采集仪每秒取得多少次样本？";
        var source = Map.of("sourceUrl", "https://example.com/fixture/instrument", "sourceRole", "RELEASE",
                "sourceLocator", "Isolated integration fixture");
        var first = upload(projectA, null, "instrument-v1.md", "校准设备每秒采集 25 次样本。".getBytes(StandardCharsets.UTF_8),
                UUID.randomUUID().toString(), source);
        String v1 = versionPath(first);
        waitFor(v1, "READY");
        var oldRule = instrumentCandidate(v1, key, 25);
        body(post(owner, "/api/evaluation/cases", Map.of("documentId", first.get("documentId").asText(),
                "sourceVersionId", first.get("versionId").asText(), "caseKey", "sampling-profile", "question", question,
                "ruleKey", key, "expectedStatus", "ANSWERED", "expectedAmount", 25, "expectedUnit", "HZ")));
        submit(v1);
        publish(v1, "2020-01-01", oldRule);
        var old = body(post(readerA, "/api/agent/ask", Map.of("question", question, "projectKey", projectA, "ruleKey", key)));
        assertThat(old.at("/ruleFact/amount").asInt()).isEqualTo(25);
        assertThat(old.at("/citations/0/originalUrl").asText()).isEqualTo(source.get("sourceUrl"));
        String eventPath = "/api/agent/tasks/" + old.get("taskId").asText() + "/events";
        var events = body(get(readerA, eventPath));
        assertThat(events.size()).isGreaterThan(1);
        long lastSequence = events.get(events.size() - 1).get("sequence").asLong();
        assertThat(body(get(readerA, eventPath + "?after={cursor}", lastSequence - 1))).hasSize(1);
        assertThat(body(get(readerA, eventPath + "?after={cursor}", lastSequence)).isEmpty()).isTrue();
        assertThat(get(readerA, eventPath + "?after=-1").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get(readerB, eventPath + "?after={cursor}", lastSequence).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        var feedbackHeaders = new HttpHeaders();
        feedbackHeaders.set("Idempotency-Key", UUID.randomUUID().toString());
        var feedbackData = Map.of("answerVersion", old.get("stateVersion").asLong(), "category", "STALE_KNOWLEDGE",
                "evidenceId", old.at("/citations/0/evidenceId").asText(), "comment", "新版校准手册需核对");
        var feedback = body(readerA.exchange("/api/agent/tasks/" + old.get("taskId").asText() + "/feedback",
                HttpMethod.POST, new HttpEntity<>(feedbackData, feedbackHeaders), JsonNode.class));

        var second = upload(projectA, first.get("documentId").asText(), "instrument-v2.md",
                "校准设备每秒采集 50 次样本。".getBytes(StandardCharsets.UTF_8), UUID.randomUUID().toString(), source);
        String v2 = versionPath(second);
        waitFor(v2, "READY");
        var newRule = instrumentCandidate(v2, key, 50);
        submit(v2);
        var boundary = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).plusSeconds(6);
        long head = body(post(owner, v2 + "/publish", Map.of("expectedRevision", revision(),
                "effectiveFrom", boundary.toString(), "ruleVersionIds", List.of(newRule),
                "feedbackIds", List.of(feedback.get("id").asText())))).get("revision").asLong();

        String url = "/api/evaluation/regressions?projectKey={project}&publicationRevision={revision}";
        var queued = body(get(owner, url, projectA, head));
        assertThat(queued).hasSize(2);
        assertThat(queued.findValuesAsText("phase")).containsExactly("BEFORE", "AFTER");
        assertThat(queued.at("/1/status").asText()).isEqualTo("QUEUED");
        assertThat(get(readerB, url, projectA, head).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        var deadline = Instant.now().plusSeconds(25);
        JsonNode runs;
        do {
            runs = body(get(owner, url, projectA, head));
            if ("FAILED".equals(runs.at("/1/status").asText())) {
                break;
            }
            Thread.sleep(200);
        } while (Instant.now().isBefore(deadline));
        assertThat(runs.at("/0/status").asText()).isEqualTo("PASSED");
        assertThat(runs.at("/1/status").asText()).isEqualTo("FAILED");
        assertThat(runs.at("/1/result/failedChecks")).hasSize(1);
        assertThat(runs.at("/1/result/failedChecks/0").asText()).isEqualTo("RULE_VALUE");
        assertThat(runs.at("/1/result/actual/amount").asInt()).isEqualTo(50);
        assertThat(runs.at("/1/result/actual/citedVersionIds/0").asText()).isEqualTo(second.get("versionId").asText());
        assertThat(body(get(owner, "/api/agent/feedback?projectKey={project}", projectA)).get(0)
                .get("resolvedRevision").asLong()).isEqualTo(head);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_task WHERE original_query = ? AND project_key = ?",
                Long.class, question, projectA)).isEqualTo(1);
    }

    private String instrumentCandidate(String path, String key, int value) {
        var chunk = body(get(owner, path + "/chunks")).get(0);
        return body(post(owner, path + "/rules", Map.of("ruleKey", key, "amount", value, "unit", "HZ",
                "sourceChunkId", chunk.get("chunkId").asText()))).get("ruleVersionId").asText();
    }

    private JsonNode upload(String project, String document, String filename, byte[] bytes, String key) {
        return upload(project, document, filename, bytes, key, Map.of());
    }

    private JsonNode upload(String project, String document, String filename, byte[] bytes, String key,
                            Map<String, String> source) {
        var multipart = new LinkedMultiValueMap<String, Object>();
        multipart.add("file", new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        });
        if (project != null) {
            multipart.add("projectKey", project);
        }
        multipart.add("authority", "OFFICIAL_POLICY");
        source.forEach(multipart::add);
        if (document != null) {
            multipart.add("documentId", document);
        }
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        headers.set("Idempotency-Key", key);
        var response = owner.exchange("/api/documents", HttpMethod.POST, new HttpEntity<>(multipart, headers), JsonNode.class);
        assertThat(response.getStatusCode()).withFailMessage("Upload response: %s", response.getBody())
                .isEqualTo(HttpStatus.ACCEPTED);
        return response.getBody();
    }

    private JsonNode waitFor(String version, String state) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(25));
        JsonNode data;
        do {
            data = body(get(owner, version));
            String current = data.at("/version/ingestStatus").asText();
            if (current.equals(state)) {
                return data;
            }
            if (current.equals("FAILED")) {
                break;
            }
            Thread.sleep(200);
        } while (Instant.now().isBefore(deadline));
        throw new AssertionError("Expected " + state + " but received " + data);
    }

    private void submit(String version) {
        assertThat(body(post(owner, version + "/submit", null)).get("reviewStatus").asText()).isEqualTo("PENDING");
    }

    private void publish(String version, String from, String ruleId) {
        body(post(owner, version + "/publish", Map.of("expectedRevision", revision(),
                "effectiveFrom", from, "ruleVersionIds", List.of(ruleId))));
    }

    private long revision() {
        return body(get(owner, "/api/knowledge/revision")).get("revision").asLong();
    }

    private static JsonNode assertRule(String project, TestRestTemplate reader, String date, int days) {
        var result = body(get(reader, RULE, project, date));
        assertThat(result.get("amount").asInt()).isEqualTo(days);
        return result;
    }

    private static String ruleId(JsonNode draft) {
        return draft.at("/ruleCandidates/0/ruleVersionId").asText();
    }

    private static String versionPath(JsonNode version) {
        return "/api/documents/" + version.get("documentId").asText() + "/versions/" + version.get("versionId").asText();
    }

    private static ResponseEntity<JsonNode> get(TestRestTemplate client, String path, Object... variables) {
        return client.getForEntity(path, JsonNode.class, variables);
    }

    private static ResponseEntity<JsonNode> post(TestRestTemplate client, String path, Object data) {
        return client.postForEntity(path, data, JsonNode.class);
    }

    private static JsonNode body(ResponseEntity<JsonNode> response) {
        assertThat(response.getStatusCode()).withFailMessage("HTTP %s: %s", response.getStatusCode(), response.getBody())
                .isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private UUID space(String key) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO knowledge_space(id,scope,project_key,display_name) VALUES (?,'PROJECT',?,?)", id, key, key);
        return id;
    }

    private UUID user(String subject, String hash) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,login_subject,display_name,password_hash) VALUES (?,?,?,?)", id, subject, subject, hash);
        return id;
    }

    private void member(UUID space, UUID user, String role) {
        jdbc.update("INSERT INTO project_member(space_id,user_id,role) VALUES (?,?,?)", space, user, role);
    }

    private static byte[] pdf() throws IOException {
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            var page = new PDPage();
            document.addPage(page);
            try (var stream = new PDPageContentStream(document, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 14);
                stream.newLineAtOffset(60, 720);
                stream.showText("Refund period: 7 days.");
                stream.endText();
            }
            document.save(bytes);
            return bytes.toByteArray();
        }
    }

    private static byte[] word(String text) throws IOException {
        try (var document = new XWPFDocument(); var bytes = new ByteArrayOutputStream()) {
            var heading = document.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("Refund policy");
            document.createParagraph().createRun().setText(text);
            document.write(bytes);
            return bytes.toByteArray();
        }
    }
}
