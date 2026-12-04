package cn.knowledgeharness.knowledge.storage;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Optional;

public interface DocumentObjectStore {

    /**
     * Stores a file under its assigned key. Returns false if the key already exists.
     */
    boolean putIfAbsent(String key, Path file, String mediaType);

    /**
     * Opens an existing object. The caller closes the stream.
     */
    Optional<InputStream> open(String key);
}
