package cn.knowledgeharness.web;

import cn.knowledgeharness.knowledge.catalog.IntakeService;
import cn.knowledgeharness.knowledge.catalog.IntakeStore.Decision;
import cn.knowledgeharness.knowledge.catalog.IntakeStore.Mapping;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

@RestController
@RequestMapping("/api/intakes")
class IntakeController {
    private final IntakeService intakes;

    IntakeController(IntakeService intakes) {
        this.intakes = intakes;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<IntakeService.View> submit(Principal actor, @RequestParam MultipartFile file,
                                               @RequestParam(required = false) String title,
                                               @RequestParam(required = false) String sourceUrl,
                                               @RequestParam(required = false) String sourceLocator,
                                               @RequestParam(required = false) String sourceKey,
                                               @RequestParam(required = false) String reviewer,
                                               @RequestHeader(name = "Idempotency-Key", required = false) String key)
            throws IOException {
        try (var input = file.getInputStream()) {
            var submission = new IntakeService.Submission(title, file.getOriginalFilename(), file.getSize(),
                    key, new SourceMetadata(sourceUrl, sourceLocator, null), sourceKey, reviewer);
            return ResponseEntity.accepted().body(intakes.submit(actor.getName(), submission, input));
        }
    }

    @GetMapping
    List<IntakeService.View> list(Principal actor, @RequestParam(defaultValue = "0") int page) {
        return intakes.list(actor.getName(), page);
    }

    @GetMapping("/{id}")
    IntakeService.View detail(Principal actor, @PathVariable UUID id) {
        return intakes.detail(actor.getName(), id);
    }

    @GetMapping("/{id}/file")
    ResponseEntity<InputStreamResource> file(Principal actor, @PathVariable UUID id) {
        var download = intakes.download(actor.getName(), id);
        var file = download.file();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(file.mediaType())).contentLength(file.byteSize())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(file.filename(), StandardCharsets.UTF_8).build().toString())
                .body(new InputStreamResource(download.stream()));
    }

    @PostMapping("/{id}/confirm")
    IntakeService.View confirm(Principal actor, @PathVariable UUID id, @RequestBody Decision decision) throws IOException {
        return intakes.confirm(actor.getName(), id, decision);
    }

    @PutMapping("/mappings")
    Mapping mapping(Principal actor, @RequestBody Mapping mapping) {
        return intakes.saveMapping(actor.getName(), mapping);
    }
}
