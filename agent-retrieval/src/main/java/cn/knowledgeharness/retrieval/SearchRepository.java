package cn.knowledgeharness.retrieval;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static cn.knowledgeharness.retrieval.SearchModel.*;

public interface SearchRepository {

    void requireVisibleScope(String subject, String projectKey);

    List<SearchHit> keyword(String subject, String projectKey, long revision, OffsetDateTime asOf,
                            String terms, int limit);

    List<SearchHit> keywordAny(String subject, String projectKey, long revision, OffsetDateTime asOf,
                               String terms, int limit);

    List<SearchHit> vector(String subject, String projectKey, long revision, OffsetDateTime asOf,
                           String modelKey, float[] embedding, int limit, boolean bodyOnly);

    List<Evidence> recordByIdentifier(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                      String identifier, int limit);

    Optional<RuleResult> rule(String subject, String projectKey, long revision, OffsetDateTime asOf, String ruleKey);

    List<RuleOption> ruleOptions(String subject, String projectKey, long revision, OffsetDateTime asOf);

    List<RuleObservation> ruleObservations(String subject, String projectKey, long revision, OffsetDateTime asOf,
                                           String ruleKey);

    List<Evidence> activeEvidence(String subject, String projectKey, long revision, OffsetDateTime asOf, Set<UUID> chunks);
}
