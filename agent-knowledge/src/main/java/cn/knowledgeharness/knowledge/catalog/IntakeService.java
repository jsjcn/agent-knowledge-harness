package cn.knowledgeharness.knowledge.catalog;

import cn.knowledgeharness.knowledge.indexing.DocumentParser;
import cn.knowledgeharness.knowledge.indexing.DocumentPreprocessing;
import cn.knowledgeharness.knowledge.storage.DocumentObjectStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.IntStream;

import static cn.knowledgeharness.knowledge.catalog.IntakeStore.*;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.*;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

public final class IntakeService {
    private static final int PREVIEW_BLOCKS = 12;
    private static final int PREVIEW_LENGTH = 700;
    private static final String GLOBAL = "GLOBAL";

    private final IntakeStore store;
    private final KnowledgeCatalog catalog;
    private final DocumentObjectStore objects;
    private final DocumentService documents;
    private final DocumentParser parser;
    private final IntakeClassifier classifier;

    public IntakeService(IntakeStore store, KnowledgeCatalog catalog, DocumentObjectStore objects,
                         DocumentService documents, DocumentParser parser, IntakeClassifier classifier) {
        this.store = store;
        this.catalog = catalog;
        this.objects = objects;
        this.documents = documents;
        this.parser = parser;
        this.classifier = classifier;
    }

    public record Submission(String title, String filename, long bytes, String uploadKey, SourceMetadata source,
                             String sourceKey, String reviewer) {}
    public record View(UUID id, String uploader, String reviewer, String title, String filename, Status status,
                       SourceMetadata source, String sourceKey, Suggestion suggestion, Decision decision,
                       String decidedBy, OffsetDateTime decidedAt, UUID documentId, UUID versionId, String errorCode,
                       OffsetDateTime createdAt, List<SourceBlock> preview, List<SpaceView> destinations) {}
    public record Download(StoredFile file, InputStream stream) {}

    public View submit(String subject, Submission request, InputStream stream) throws IOException {
        String filename = DocumentService.cleanFilename(request.filename());
        Format format = Format.fromFilename(filename);
        String title = DocumentService.cleanTitle(request.title(), filename);
        DocumentService.validateSize(request.bytes());
        String key = DocumentService.uploadKey(request.uploadKey());
        SourceMetadata source = DocumentService.validatedSource(request.source());
        String sourceKey = sourceKey(request.sourceKey());
        String reviewer = subjectName(request.reviewer());
        if (Objects.equals(subject, reviewer)) {
            reviewer = null;
        }
        if (reviewer != null && reviewSpaces(subject, reviewer).isEmpty()) {
            throw new KnowledgeException(INVALID_REQUEST, "Choose a reviewer who can publish in a space you can access.");
        }

        var temp = Files.createTempFile("harness-intake-", ".tmp");
        try {
            String hash = DocumentService.copyUpload(temp, stream, request.bytes());
            String fingerprint = DocumentService.fingerprint(String.join("\0", hash, title, filename,
                    String.valueOf(source), String.valueOf(sourceKey), String.valueOf(reviewer)));
            var id = UUID.randomUUID();
            var row = store.reserve(new Upload(id, subject, key, fingerprint, title, filename, request.bytes(),
                    "intake/" + id, source, sourceKey, reviewer));
            if (!row.upload().fingerprint().equals(fingerprint)) {
                throw new KnowledgeException(CONFLICT, "Idempotency-Key is already bound to another intake.");
            }
            if (row.status() == Status.STAGING) {
                objects.putIfAbsent(row.upload().objectKey(), temp, format.mediaType());
                store.queued(row.upload().id());
            }
            return detail(subject, row.upload().id());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public List<View> list(String subject, int page) {
        if (page < 0 || page > 10000) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid intake page.");
        }
        return store.list(subject, page).stream().filter(row -> canRead(subject, row))
                .map(row -> view(subject, row, List.of(), List.of())).toList();
    }

    public View detail(String subject, UUID id) {
        var row = item(subject, id);
        var spaces = destinations(subject, row);
        var preview = row.blocks() == null ? List.<SourceBlock>of() : row.blocks().stream().limit(PREVIEW_BLOCKS)
                .map(block -> new SourceBlock(shorten(block.content()), block.anchor())).toList();
        return view(subject, row, preview, spaces);
    }

    public Download download(String subject, UUID id) {
        var row = item(subject, id);
        var upload = row.upload();
        var file = new StoredFile(upload.objectKey(), upload.filename(), Format.fromFilename(upload.filename()).mediaType(),
                upload.byteSize());
        return new Download(file, objects.open(file.objectKey()).orElseThrow(KnowledgeException::notFound));
    }

    public View confirm(String subject, UUID id, Decision request) throws IOException {
        var row = item(subject, id);
        var reason = request.reason() == null ? null : request.reason().strip();
        if (request.projectKey() == null || request.authority() == null || request.sourceRole() == null
                || (reason != null && (reason.length() > 300 || reason.codePoints().anyMatch(Character::isISOControl)))) {
            throw new KnowledgeException(INVALID_REQUEST, "Choose the destination, authority and source role explicitly.");
        }
        if (destinations(subject, row).stream().noneMatch(space -> key(space).equals(request.projectKey()))) {
            throw KnowledgeException.notFound();
        }
        var decision = new Decision(request.projectKey(), request.authority(), request.sourceRole(), request.documentId(), reason);
        String project = GLOBAL.equals(decision.projectKey()) ? null : decision.projectKey();
        if (decision.documentId() != null && catalog.versions(subject, decision.documentId()).stream()
                .noneMatch(version -> Objects.equals(project, version.projectKey()))) {
            throw KnowledgeException.notFound();
        }
        if (row.status() == Status.REVIEW) {
            store.decide(id, subject, decision);
            row = item(subject, id);
        }
        if (!subject.equals(row.decidedBy()) || !decision.equals(row.decision())
                || (row.status() != Status.CONFIRMING && row.status() != Status.FILED)) {
            throw new KnowledgeException(CONFLICT, "Intake is not ready or has a different filing decision.");
        }
        if (row.status() == Status.CONFIRMING) {
            var upload = row.upload();
            var original = upload.source();
            var source = new SourceMetadata(original == null ? null : original.url(),
                    original == null ? null : original.locator(), decision.sourceRole());
            try (var stream = objects.open(upload.objectKey()).orElseThrow(KnowledgeException::notFound)) {
                var version = documents.uploadPrepared(subject, decision.documentId(), project, upload.title(),
                        upload.filename(), decision.authority(), "intake:" + id, upload.byteSize(), stream, source, row.blocks());
                store.filed(id, subject, version);
            }
        }
        return detail(subject, id);
    }

    public Mapping saveMapping(String subject, Mapping request) {
        if (catalog.visibleSpaces(subject).stream().noneMatch(space -> space.projectKey() == null && space.canPublish())) {
            throw new KnowledgeException(FORBIDDEN, "Only a shared knowledge owner can configure trusted sources.");
        }
        String key = sourceKey(request.sourceKey());
        String uploader = subjectName(request.trustedUploader());
        if (key == null || uploader == null || request.projectKey() == null) {
            throw new KnowledgeException(INVALID_REQUEST, "Provide the source identifier, trusted uploader and destination.");
        }
        if (editable(subject).stream().noneMatch(space -> key(space).equals(request.projectKey()))
                || editable(uploader).stream().noneMatch(space -> key(space).equals(request.projectKey()))) {
            throw KnowledgeException.notFound();
        }
        var mapping = new Mapping(key, uploader, request.projectKey());
        store.saveMapping(subject, mapping);
        return mapping;
    }

    public void runNext() {
        store.claim().ifPresent(this::preprocess);
    }

    private void preprocess(Item row) {
        var upload = row.upload();
        try {
            var blocks = DocumentPreprocessing.parseStored(objects, parser, upload.objectKey(), upload.filename());
            if (blocks.isEmpty()) {
                store.fail(row, "INVALID_DOCUMENT", false);
                return;
            }
            store.complete(row, blocks, suggest(upload, blocks));
        } catch (DocumentParser.TemporaryFailure failure) {
            store.fail(row, failure.code(), true);
        } catch (IOException | RuntimeException failure) {
            store.fail(row, "PREPROCESSING_TEMPORARILY_FAILED", true);
        }
    }

    private Suggestion suggest(Upload upload, List<SourceBlock> blocks) {
        var spaces = editable(upload.uploader());
        if (upload.sourceKey() != null) {
            var mapping = store.mapping(upload.sourceKey(), upload.uploader());
            if (mapping.isPresent() && spaces.stream().anyMatch(space -> key(space).equals(mapping.get().projectKey()))) {
                return new Suggestion(mapping.get().projectKey(), null, null, List.of(), Basis.SOURCE_MAPPING);
            }
        }
        if (spaces.isEmpty() && upload.reviewer() != null) {
            spaces = reviewSpaces(upload.uploader(), upload.reviewer());
        }
        if (spaces.isEmpty()) {
            return null;
        }
        var excerpts = IntStream.range(0, Math.min(PREVIEW_BLOCKS, blocks.size()))
                .mapToObj(index -> {
                    var block = blocks.get(index);
                    var section = block.anchor().section();
                    return new IntakeClassifier.Excerpt(index + 1, section == null ? null : shorten(section),
                            shorten(block.content()));
                }).toList();
        var candidates = spaces.stream().limit(50).toList();
        try {
            var hint = classifier.suggest(upload.title(), excerpts, candidates);
            if (hint == null || candidates.stream().noneMatch(space -> key(space).equals(hint.projectKey()))
                    || hint.evidence() == null || hint.evidence().isEmpty()
                    || hint.evidence().stream().anyMatch(number -> number == null || number < 1 || number > excerpts.size())) {
                return null;
            }
            return new Suggestion(hint.projectKey(), hint.authority(), hint.sourceRole(),
                    hint.evidence().stream().distinct().limit(3).toList(), Basis.CONTENT);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private Item item(String subject, UUID id) {
        return store.find(subject, id).filter(row -> canRead(subject, row)).orElseThrow(KnowledgeException::notFound);
    }

    private boolean canRead(String subject, Item row) {
        return subject.equals(row.upload().uploader()) || !reviewSpaces(row.upload().uploader(), subject).isEmpty();
    }

    private List<SpaceView> destinations(String subject, Item row) {
        return subject.equals(row.upload().uploader()) ? editable(subject) : reviewSpaces(row.upload().uploader(), subject);
    }

    private List<SpaceView> reviewSpaces(String submitter, String reviewer) {
        var keys = catalog.visibleSpaces(submitter).stream().map(SpaceView::spaceId).toList();
        return catalog.visibleSpaces(reviewer).stream().filter(space -> space.canPublish() && keys.contains(space.spaceId())).toList();
    }

    private List<SpaceView> editable(String subject) {
        return catalog.visibleSpaces(subject).stream().filter(SpaceView::canEdit).toList();
    }

    private static View view(String subject, Item row, List<SourceBlock> blocks, List<SpaceView> destinations) {
        var upload = row.upload();
        var suggestion = row.suggestion();
        if (suggestion != null && destinations.stream().noneMatch(space -> key(space).equals(row.suggestion().projectKey()))) {
            suggestion = null;
        }
        boolean canSeeDecision = row.decision() != null && (subject.equals(upload.uploader())
                || destinations.stream().anyMatch(space -> key(space).equals(row.decision().projectKey())));
        return new View(upload.id(), upload.uploader(), upload.reviewer(), upload.title(), upload.filename(), row.status(),
                upload.source(), upload.sourceKey(), suggestion, canSeeDecision ? row.decision() : null,
                canSeeDecision ? row.decidedBy() : null, canSeeDecision ? row.decidedAt() : null,
                canSeeDecision ? row.documentId() : null, canSeeDecision ? row.versionId() : null,
                row.errorCode(), row.createdAt(), blocks, destinations);
    }

    private static String key(SpaceView space) {
        return space.projectKey() == null ? GLOBAL : space.projectKey();
    }

    private static String sourceKey(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (!value.matches("[A-Za-z0-9._:/-]{1,150}")) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid source identifier.");
        }
        return value;
    }

    private static String subjectName(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String name = value.strip();
        if (name.length() > 150 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid account identifier.");
        }
        return name;
    }

    private static String shorten(String value) {
        return value.length() > PREVIEW_LENGTH
                ? value.substring(0, Character.isHighSurrogate(value.charAt(PREVIEW_LENGTH - 1))
                        ? PREVIEW_LENGTH - 1 : PREVIEW_LENGTH) : value;
    }
}
