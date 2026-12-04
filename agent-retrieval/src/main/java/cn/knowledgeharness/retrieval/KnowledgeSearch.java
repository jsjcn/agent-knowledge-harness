package cn.knowledgeharness.retrieval;

import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.knowledge.indexing.EmbeddingPort;
import cn.knowledgeharness.knowledge.indexing.SearchTerms;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.INVALID_REQUEST;
import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.EMBEDDING_UNAVAILABLE;
import static cn.knowledgeharness.retrieval.SearchModel.*;

public final class KnowledgeSearch {

    private final SearchRepository repository;
    private final KnowledgeCatalog catalog;
    private final SearchTerms searchTerms;
    private final EmbeddingPort embeddings;
    private final Clock clock;

    public KnowledgeSearch(SearchRepository repository, KnowledgeCatalog catalog, SearchTerms searchTerms,
                           EmbeddingPort embeddings, Clock clock) {
        this.repository = repository;
        this.catalog = catalog;
        this.searchTerms = searchTerms;
        this.embeddings = embeddings;
        this.clock = clock;
    }

    public SearchResult search(String subject, String project, String query, Mode mode,
                               OffsetDateTime asOf, int limit) {
        return search(subject, project, query, mode, limit, snapshot(subject, project, asOf));
    }

    public Snapshot snapshot(String subject, String project, OffsetDateTime asOf) {
        repository.requireVisibleScope(subject, project);
        return new Snapshot(catalog.currentRevision(subject), asOf == null ? OffsetDateTime.now(clock) : asOf);
    }

    public void requireVisibleScope(String subject, String project) {
        repository.requireVisibleScope(subject, project);
    }

    public SearchResult search(String subject, String project, String query, Mode mode, int limit, Snapshot snapshot) {
        if (query.isBlank() || query.length() > 500 || query.indexOf('\0') >= 0 || limit < 1 || limit > 30) {
            throw new KnowledgeException(INVALID_REQUEST, "Use a query of 1–500 characters and a limit of 1–30.");
        }
        repository.requireVisibleScope(subject, project);
        long revision = snapshot.revision();
        OffsetDateTime at = snapshot.asOf();
        String model = null;
        List<SearchHit> hits;
        if (mode == Mode.VECTOR) {
            model = embeddings.modelKey();
            hits = repository.vector(subject, project, revision, at, model, queryEmbedding(query), limit, false);
        } else if (mode == Mode.HYBRID) {
            model = embeddings.modelKey();
            var tokens = searchTerms.tokenize(query).stream().distinct().limit(32).toList();
            var lexical = tokens.isEmpty() ? List.<SearchHit>of() : repository.keywordAny(subject, project, revision,
                    at, String.join(" ", tokens), 30);
            float[] vector;
            try {
                vector = queryEmbedding(query);
            } catch (KnowledgeException unavailable) {
                if (unavailable.kind() != EMBEDDING_UNAVAILABLE) throw unavailable;
                return new SearchResult(revision, at, Mode.KEYWORD, null, fuse(lexical, List.of(), limit));
            }
            var semantic = repository.vector(subject, project, revision, at, model, vector, 30, true);
            hits = fuse(lexical, semantic, limit);
        } else {
            var tokens = searchTerms.tokenize(query);
            hits = tokens.isEmpty() ? List.of() : repository.keyword(subject, project, revision, at,
                    String.join(" ", tokens), limit);
        }
        return new SearchResult(revision, at, mode, model, hits);
    }

    public RuleResult rule(String subject, String project, String key, OffsetDateTime asOf) {
        return findRule(subject, project, key, snapshot(subject, project, asOf)).orElseThrow(KnowledgeException::notFound);
    }

    public List<Evidence> recordByIdentifier(String subject, String project, Snapshot snapshot, String identifier) {
        if (project == null || !identifier.matches("[A-Z][A-Z0-9]{0,23}[-_][A-Z0-9]+(?:[-_][A-Z0-9]+)*")) {
            throw new KnowledgeException(INVALID_REQUEST, "Use a project and an exact record identifier.");
        }
        repository.requireVisibleScope(subject, project);
        return repository.recordByIdentifier(subject, project, snapshot.revision(), snapshot.asOf(), identifier, 6);
    }

    public Optional<RuleResult> findRule(String subject, String project, String key, Snapshot snapshot) {
        if (!key.matches("[a-z][a-z0-9_]{0,63}")) {
            throw new KnowledgeException(INVALID_REQUEST, "Invalid rule key.");
        }
        repository.requireVisibleScope(subject, project);
        return repository.rule(subject, project, snapshot.revision(), snapshot.asOf(), key);
    }

    public List<RuleOption> ruleOptions(String subject, String project, Snapshot snapshot) {
        repository.requireVisibleScope(subject, project);
        return repository.ruleOptions(subject, project, snapshot.revision(), snapshot.asOf());
    }

    public List<Evidence> revalidate(String subject, String project, OffsetDateTime asOf, Set<UUID> chunks) {
        var current = snapshot(subject, project, asOf);
        return activeAt(subject, project, current, chunks);
    }

    public List<Evidence> activeAt(String subject, String project, Snapshot snapshot, Set<UUID> chunks) {
        repository.requireVisibleScope(subject, project);
        return chunks.isEmpty() ? List.of() : repository.activeEvidence(subject, project, snapshot.revision(),
                snapshot.asOf(), chunks);
    }

    public List<RuleObservation> ruleObservations(String subject, String project, String key, Snapshot snapshot) {
        repository.requireVisibleScope(subject, project);
        return repository.ruleObservations(subject, project, snapshot.revision(), snapshot.asOf(), key);
    }

    private static List<SearchHit> fuse(List<SearchHit> lexical, List<SearchHit> semantic, int limit) {
        var scores = new HashMap<UUID, SearchHit>();
        for (var ranking : List.of(lexical, semantic)) {
            for (int i = 0; i < ranking.size(); i++) {
                var hit = ranking.get(i);
                var previous = scores.get(hit.evidence().evidenceId());
                double score = (previous == null ? 0 : previous.score()) + 1.0 / (61 + i);
                scores.put(hit.evidence().evidenceId(), new SearchHit(hit.evidence(), score));
            }
        }
        var perDocument = new HashMap<UUID, Integer>();
        var result = new ArrayList<SearchHit>();
        var sorted = scores.values().stream().sorted(Comparator.comparingDouble(SearchHit::score).reversed()
                .thenComparing(hit -> hit.evidence().evidenceId())).toList();
        for (var hit : sorted) {
            if (perDocument.merge(hit.evidence().documentId(), 1, Integer::sum) <= 3) {
                result.add(hit);
            }
            if (result.size() == limit) {
                break;
            }
        }
        return result;
    }

    private float[] queryEmbedding(String query) {
        try {
            var vectors = embeddings.embed(List.of(query));
            if (vectors.size() != 1) {
                throw new IllegalArgumentException("Embedding response count did not match the input.");
            }
            return EmbeddingPort.requireValid(vectors.getFirst());
        } catch (RuntimeException exception) {
            throw new KnowledgeException(EMBEDDING_UNAVAILABLE, "The embedding provider is temporarily unavailable.");
        }
    }
}
