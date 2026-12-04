package cn.knowledgeharness.knowledge.catalog;

public final class KnowledgeException extends RuntimeException {

    public enum Kind {
        INVALID_REQUEST, NOT_FOUND, FORBIDDEN, CONFLICT, UNSUPPORTED_FORMAT, EMBEDDING_UNAVAILABLE
    }

    private final Kind kind;

    public KnowledgeException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }

    public static KnowledgeException notFound() {
        return new KnowledgeException(Kind.NOT_FOUND, "Knowledge resource not found.");
    }
}
