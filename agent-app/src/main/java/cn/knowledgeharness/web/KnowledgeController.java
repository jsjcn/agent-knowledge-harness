package cn.knowledgeharness.web;

import cn.knowledgeharness.knowledge.catalog.DocumentService;
import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.retrieval.KnowledgeSearch;
import cn.knowledgeharness.retrieval.SearchModel.Mode;
import cn.knowledgeharness.retrieval.SearchModel.RuleResult;
import cn.knowledgeharness.retrieval.SearchModel.SearchResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.INVALID_REQUEST;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

@RestController
@RequestMapping("/api")
class KnowledgeController {

    private static final String VERSION = "/documents/{documentId}/versions/{versionId}";
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private final DocumentService documents;
    private final KnowledgeCatalog catalog;
    private final KnowledgeSearch search;

    KnowledgeController(DocumentService documents, KnowledgeCatalog catalog, KnowledgeSearch search) {
        this.documents = documents;
        this.catalog = catalog;
        this.search = search;
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<VersionView> upload(Principal actor, @RequestParam MultipartFile file,
                                       @RequestParam(required = false) UUID documentId,
                                       @RequestParam(required = false) String projectKey,
                                       @RequestParam(required = false) String title,
                                       @RequestParam(defaultValue = "APPROVED_REFERENCE") Authority authority,
                                       @RequestParam(required = false) String sourceUrl,
                                       @RequestParam(required = false) String sourceLocator,
                                       @RequestParam(required = false) SourceRole sourceRole,
                                       @RequestHeader(name = "Idempotency-Key", required = false) String uploadKey)
            throws IOException {
        try (var stream = file.getInputStream()) {
            return ResponseEntity.accepted().body(documents.upload(actor.getName(), documentId, project(projectKey),
                    title, file.getOriginalFilename(), authority, uploadKey, file.getSize(), stream,
                    new SourceMetadata(sourceUrl, sourceLocator, sourceRole)));
        }
    }

    @GetMapping(VERSION)
    VersionDetails version(Principal actor, @PathVariable UUID documentId, @PathVariable UUID versionId) {
        return catalog.version(actor.getName(), documentId, versionId);
    }

    @GetMapping("/documents/{documentId}/versions")
    List<VersionView> versions(Principal actor, @PathVariable UUID documentId) {
        return catalog.versions(actor.getName(), documentId);
    }

    @GetMapping("/documents")
    DocumentPage documents(Principal actor, @RequestParam(required = false) String projectKey,
                           @RequestParam(required = false) String title, @RequestParam(defaultValue = "0") int page,
                           @RequestParam(defaultValue = "25") int size) {
        return catalog.documents(actor.getName(), project(projectKey), title, page, size);
    }

    @GetMapping(VERSION + "/chunks")
    List<ChunkView> chunks(Principal actor, @PathVariable UUID documentId, @PathVariable UUID versionId) {
        return catalog.chunks(actor.getName(), documentId, versionId);
    }

    @GetMapping(VERSION + "/file")
    ResponseEntity<InputStreamResource> file(Principal actor, @PathVariable UUID documentId, @PathVariable UUID versionId) {
        var file = catalog.file(actor.getName(), documentId, versionId);
        var stream = documents.open(file).orElseThrow(KnowledgeException::notFound);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(file.mediaType())).contentLength(file.byteSize())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(file.filename(), StandardCharsets.UTF_8).build().toString())
                .body(new InputStreamResource(stream));
    }

    @PostMapping(VERSION + "/submit")
    VersionView submit(Principal actor, @PathVariable UUID documentId, @PathVariable UUID versionId) {
        return catalog.submit(actor.getName(), documentId, versionId);
    }

    @PostMapping(VERSION + "/reject")
    VersionView reject(Principal actor, @PathVariable UUID documentId, @PathVariable UUID versionId) {
        return catalog.reject(actor.getName(), documentId, versionId);
    }

    @PostMapping(VERSION + "/rules")
    RuleCandidate proposeRule(Principal actor, @PathVariable UUID documentId, @PathVariable UUID versionId,
                              @RequestBody RuleInput rule) {
        return catalog.proposeRule(actor.getName(), documentId, versionId, rule);
    }

    @PostMapping(VERSION + "/publish")
    PublicationView publish(Principal actor, @PathVariable UUID documentId, @PathVariable UUID versionId,
                            @Valid @RequestBody PublicationBody request) {
        return catalog.publish(actor.getName(), documentId, versionId, request.command(false));
    }

    @PostMapping(VERSION + "/archive")
    PublicationView archive(Principal actor, @PathVariable UUID documentId, @PathVariable UUID versionId,
                            @Valid @RequestBody PublicationBody request) {
        return catalog.publish(actor.getName(), documentId, versionId, request.command(true));
    }

    @GetMapping("/knowledge/revision")
    Map<String, Long> revision(Principal actor) {
        return Map.of("revision", catalog.currentRevision(actor.getName()));
    }

    @GetMapping("/projects")
    List<SpaceView> spaces(Principal actor) {
        return catalog.visibleSpaces(actor.getName());
    }

    @PostMapping("/projects")
    ResponseEntity<SpaceView> createProject(Principal actor, @RequestBody ProjectBody body) {
        return ResponseEntity.status(201).body(catalog.createProject(actor.getName(), body.projectKey(), body.displayName()));
    }

    @PatchMapping("/projects/{projectKey}")
    SpaceView renameProject(Principal actor, @PathVariable String projectKey, @RequestBody ProjectBody body) {
        return catalog.renameProject(actor.getName(), project(projectKey), body.displayName());
    }

    @PutMapping("/projects/{projectKey}/routing")
    SpaceView configureRouting(Principal actor, @PathVariable String projectKey, @Valid @RequestBody RoutingBody body) {
        return catalog.configureRouting(actor.getName(), project(projectKey),
                new RoutingHints(body.aliases(), body.identifierPrefixes(), body.identifiers()));
    }

    @GetMapping("/projects/{projectKey}/members")
    List<MemberView> members(Principal actor, @PathVariable String projectKey) {
        return catalog.members(actor.getName(), project(projectKey));
    }

    @PutMapping("/projects/{projectKey}/members/{member}")
    MemberView putMember(Principal actor, @PathVariable String projectKey, @PathVariable String member,
                         @Valid @RequestBody MembershipBody request) {
        return catalog.putMember(actor.getName(), project(projectKey), member, request.role(), request.enabled());
    }

    @GetMapping("/knowledge/search")
    SearchResult search(Principal actor, @RequestParam(required = false) String projectKey,
                        @RequestParam String query, @RequestParam(defaultValue = "KEYWORD") Mode mode,
                        @RequestParam(required = false) String asOf, @RequestParam(defaultValue = "8") int limit) {
        return search.search(actor.getName(), project(projectKey), query, mode, time(asOf), limit);
    }

    @GetMapping("/knowledge/rules/{ruleKey}")
    RuleResult rule(Principal actor, @PathVariable String ruleKey, @RequestParam(required = false) String projectKey,
                    @RequestParam(required = false) String asOf) {
        return search.rule(actor.getName(), project(projectKey), ruleKey, time(asOf));
    }

    static String project(String value) {
        if (value != null && !value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid project key.");
        }
        return value;
    }

    static OffsetDateTime time(String value) {
        if (value == null) {
            return null;
        }
        try {
            if (value.length() == 10) {
                return LocalDate.parse(value).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime();
            }
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException exception) {
            throw new KnowledgeException(INVALID_REQUEST, "Use an ISO date or a timestamp with an offset.");
        }
    }

    record PublicationBody(@NotNull @Min(0) Long expectedRevision, String effectiveFrom, String effectiveTo,
                           @Size(max = 40) List<@NotNull UUID> ruleVersionIds,
                           @Size(max = 40) List<@NotNull UUID> feedbackIds) {
        PublicationCommand command(boolean archive) {
            return new PublicationCommand(expectedRevision, time(effectiveFrom), time(effectiveTo), ruleVersionIds,
                    archive, feedbackIds);
        }
    }

    record MembershipBody(@NotNull ProjectRole role, @NotNull Boolean enabled) {
    }

    record ProjectBody(String projectKey, String displayName) {
    }

    record RoutingBody(@Size(max = 24) List<@NotBlank @Size(max = 60) String> aliases,
                       @Size(max = 24) List<@NotBlank @Size(max = 25) String> identifierPrefixes,
                       @Size(max = 100) List<@NotBlank @Size(max = 73) String> identifiers) {
    }
}
