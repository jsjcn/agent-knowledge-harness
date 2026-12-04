package cn.knowledgeharness.knowledge.storage;

public class ObjectStorageUnavailableException extends RuntimeException {

    public ObjectStorageUnavailableException(Throwable cause) {
        super("Document storage operation failed.", cause);
    }
}
