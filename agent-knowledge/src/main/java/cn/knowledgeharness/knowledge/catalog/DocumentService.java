package cn.knowledgeharness.knowledge.catalog;

import cn.knowledgeharness.knowledge.storage.DocumentObjectStore;
import cn.knowledgeharness.knowledge.storage.ObjectStorageUnavailableException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.INVALID_REQUEST;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeModel.*;

public final class DocumentService {

    public static final long MAX_FILE_BYTES = 20 * 1024 * 1024;

    private final KnowledgeCatalog catalog;
    private final DocumentObjectStore objects;

    public DocumentService(KnowledgeCatalog catalog, DocumentObjectStore objects) {
        this.catalog = catalog;
        this.objects = objects;
    }

    public VersionView upload(String subject, UUID documentId, String projectKey, String title,
                              String filename, Authority authority, String uploadKey,
                              long byteSize, InputStream body, SourceMetadata sourceMetadata) throws IOException {
        return uploadPrepared(subject, documentId, projectKey, title, filename, authority, uploadKey, byteSize, body, sourceMetadata, null);
    }

    VersionView uploadPrepared(String subject, UUID documentId, String projectKey, String title,
                               String filename, Authority authority, String uploadKey, long byteSize, InputStream body,
                               SourceMetadata sourceMetadata, List<SourceBlock> prepared) throws IOException {
        var source = validatedSource(sourceMetadata);
        String cleanedName = cleanFilename(filename);
        Format format = Format.fromFilename(cleanedName);
        String cleanTitle = cleanTitle(title, cleanedName);
        validateSize(byteSize);
        String key = uploadKey(uploadKey);
        Path file = Files.createTempFile("harness-upload-", ".tmp");
        try {
            String hash = copyUpload(file, body, byteSize);
            String fingerprintInput = String.join("\0",
                    String.valueOf(documentId), String.valueOf(projectKey), cleanTitle,
                    cleanedName, authority.name(), hash);
            if (source != null) {
                fingerprintInput += "\0" + source;
            }
            String fingerprint = fingerprint(fingerprintInput);
            var reservation = catalog.reserveUpload(subject, new UploadCommand(documentId, projectKey,
                    cleanTitle, cleanedName, format, authority, byteSize, hash, key, fingerprint, source, prepared));
            var version = reservation.version();
            if (version.ingestStatus().equals("STAGING") || "UPLOAD_FAILED".equals(version.errorCode())) {
                try {
                    objects.putIfAbsent(reservation.objectKey(), file, format.mediaType());
                } catch (ObjectStorageUnavailableException exception) {
                    catalog.uploadFailed(version.versionId());
                    throw exception;
                }
                catalog.uploadStored(version.versionId());
            }
            return catalog.version(subject, version.documentId(), version.versionId()).version();
        } finally {
            Files.deleteIfExists(file);
        }
    }

    static String cleanTitle(String title, String cleanedName) {
        String cleanTitle = title == null || title.isBlank() ? cleanedName : title.strip();
        if (cleanTitle.length() > 240 || cleanTitle.indexOf('\0') >= 0) {
            throw new KnowledgeException(INVALID_REQUEST, "Document title must be at most 240 characters.");
        }
        return cleanTitle;
    }

    static void validateSize(long byteSize) {
        if (byteSize < 1 || byteSize > MAX_FILE_BYTES) {
            throw new KnowledgeException(INVALID_REQUEST, "Upload a non-empty file of at most 20 MiB.");
        }
    }

    static String uploadKey(String uploadKey) {
        String key = uploadKey == null ? UUID.randomUUID().toString() : uploadKey.strip();
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid Idempotency-Key.");
        }
        return key;
    }

    static String copyUpload(Path file, InputStream body, long byteSize) throws IOException {
        var digest = sha256();
        try (var stream = new DigestInputStream(body, digest)) {
            long copied = Files.copy(stream, file, StandardCopyOption.REPLACE_EXISTING);
            if (copied != byteSize) {
                throw new KnowledgeException(INVALID_REQUEST, "Upload size did not match the request.");
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static String fingerprint(String input) {
        return HexFormat.of().formatHex(sha256().digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    public Optional<InputStream> open(StoredFile file) {
        return objects.open(file.objectKey());
    }

    static SourceMetadata validatedSource(SourceMetadata input) {
        if (input == null || (input.url() == null && input.locator() == null && input.role() == null)) {
            return null;
        }
        String locator = input.locator() == null ? null : input.locator().strip();
        if (locator != null && (locator.length() > 300 || locator.codePoints().anyMatch(Character::isISOControl))) {
            throw new KnowledgeException(INVALID_REQUEST, "Source locator must be single line text of at most 300 characters.");
        }
        String url = input.url() == null ? null : input.url().strip();
        if (url != null) {
            try {
                var uri = URI.create(url);
                if (url.length() > 1500 || !"https".equalsIgnoreCase(uri.getScheme())
                        || uri.getHost() == null || uri.getUserInfo() != null) {
                    throw new IllegalArgumentException("Invalid source URL.");
                }
                url = uri.toASCIIString();
            } catch (IllegalArgumentException e) {
                throw new KnowledgeException(INVALID_REQUEST, "Source URL must be a valid HTTPS URL.");
            }
        }
        return new SourceMetadata(url, locator, input.role() == null ? SourceRole.REFERENCE : input.role());
    }

    static String cleanFilename(String input) {
        if (input == null) {
            throw new KnowledgeException(INVALID_REQUEST, "A filename is required.");
        }
        String name = input.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).strip();
        if (name.isBlank() || name.length() > 240 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid filename.");
        }
        return name;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
