package cn.knowledgeharness;

import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.knowledge.indexing.EmbeddingPort;
import cn.knowledgeharness.knowledge.indexing.SearchTerms;
import cn.knowledgeharness.retrieval.KnowledgeSearch;
import cn.knowledgeharness.retrieval.SearchRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static cn.knowledgeharness.knowledge.catalog.KnowledgeException.Kind.EMBEDDING_UNAVAILABLE;
import static cn.knowledgeharness.retrieval.SearchModel.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class KnowledgeSearchTest {

    @Test
    void hybridKeepsKeywordHitsInTheSameScopeAndSnapshotWhenTheEmbeddingProviderFails() {
        var repository = mock(SearchRepository.class);
        var embeddings = mock(EmbeddingPort.class);
        SearchTerms terms = query -> List.of("验收", "4");
        var search = new KnowledgeSearch(repository, mock(KnowledgeCatalog.class), terms, embeddings, Clock.systemUTC());
        var snapshot = new Snapshot(17, OffsetDateTime.parse("2026-11-28T12:00:00+08:00"));
        var evidence = new Evidence(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, UUID.randomUUID(),
                "PROJECT", "warehouse", "验收指南", "guide.md", "每箱核验 4 件。", null, "APPROVED_REFERENCE",
                "ACTIVE", snapshot.asOf(), null, "/api/file", null, null);
        String query = "验收 4 件？";
        when(embeddings.modelKey()).thenReturn("test-embedding");
        when(embeddings.embed(List.of(query))).thenThrow(new IllegalStateException("provider down"));
        when(repository.keywordAny("viewer", "warehouse", 17, snapshot.asOf(), "验收 4", 30))
                .thenReturn(List.of(new SearchHit(evidence, 1)));

        var result = search.search("viewer", "warehouse", query, Mode.HYBRID, 5, snapshot);

        assertThat(result.mode()).isEqualTo(Mode.KEYWORD);
        assertThat(result.embeddingModel()).isNull();
        assertThat(result.revision()).isEqualTo(17);
        assertThat(result.asOf()).isEqualTo(snapshot.asOf());
        assertThat(result.hits()).extracting(SearchHit::evidence).containsExactly(evidence);
        verify(repository).requireVisibleScope("viewer", "warehouse");
        verify(repository, never()).vector(anyString(), anyString(), anyLong(), any(), anyString(), any(), anyInt(), anyBoolean());
        assertThatThrownBy(() -> search.search("viewer", "warehouse", query, Mode.VECTOR, 5, snapshot))
                .isInstanceOfSatisfying(KnowledgeException.class, failure -> assertThat(failure.kind()).isEqualTo(EMBEDDING_UNAVAILABLE));
    }
}
