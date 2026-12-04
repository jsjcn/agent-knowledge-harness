package cn.knowledgeharness.infrastructure.indexing;

import cn.knowledgeharness.knowledge.catalog.DocumentService;
import cn.knowledgeharness.knowledge.catalog.IntakeClassifier;
import cn.knowledgeharness.knowledge.catalog.IntakeService;
import cn.knowledgeharness.knowledge.catalog.IntakeStore;
import cn.knowledgeharness.knowledge.catalog.KnowledgeCatalog;
import cn.knowledgeharness.knowledge.indexing.DocumentIngestion;
import cn.knowledgeharness.knowledge.indexing.DocumentParser;
import cn.knowledgeharness.knowledge.indexing.EmbeddingPort;
import cn.knowledgeharness.knowledge.indexing.SearchTerms;
import cn.knowledgeharness.knowledge.storage.DocumentObjectStore;
import cn.knowledgeharness.retrieval.KnowledgeSearch;
import cn.knowledgeharness.retrieval.SearchRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.core.env.Environment;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class IndexConfiguration {

    @Bean
    Clock knowledgeClock() {
        return Clock.systemUTC();
    }

    @Bean
    SearchTerms searchTerms() {
        return new IcuSearchTerms();
    }

    @Bean
    EmbeddingPort embeddingPort(SearchTerms terms,
                                @Value("${harness.embedding.mode}") String mode,
                                @Value("${harness.embedding.base-url}") String baseUrl,
                                @Value("${harness.embedding.path}") String path,
                                @Value("${harness.embedding.api-key}") String key,
                                @Value("${harness.embedding.model}") String model) {
        return switch (mode) {
            case "mock" -> new MockEmbedding(terms);
            case "openai" -> remoteEmbeddings(baseUrl, path, key, model);
            default -> throw new IllegalArgumentException("Embedding mode must be mock or openai.");
        };
    }

    private static EmbeddingPort remoteEmbeddings(String baseUrl, String path, String key, String model) {
        if (key.isBlank() || model.isBlank()) {
            throw new IllegalArgumentException("OpenAI embedding mode requires an API key and model.");
        }
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(12));
        var api = OpenAiApi.builder().baseUrl(baseUrl).embeddingsPath(path).apiKey(key)
                .restClientBuilder(RestClient.builder().requestFactory(factory)).build();
        var options = OpenAiEmbeddingOptions.builder().model(model).dimensions(EmbeddingPort.DIMENSIONS).build();
        var embeddingModel = new OpenAiEmbeddingModel(api, MetadataMode.NONE, options,
                RetryTemplate.builder().maxAttempts(1).build());
        String modelKey = "openai:" + model + ":" + EmbeddingPort.DIMENSIONS + ":"
                + Integer.toUnsignedString((baseUrl + path).hashCode(), 36);
        return new EmbeddingPort() {
            @Override
            public String modelKey() {
                return modelKey;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                return embeddingModel.embed(texts);
            }
        };
    }

    @Bean
    DocumentService documentService(KnowledgeCatalog catalog, DocumentObjectStore objects) {
        return new DocumentService(catalog, objects);
    }

    @Bean
    IntakeService intakeService(IntakeStore store, KnowledgeCatalog catalog, DocumentObjectStore objects,
                                DocumentService documents, DocumentParser parser, IntakeClassifier classifier) {
        return new IntakeService(store, catalog, objects, documents, parser, classifier);
    }

    @Bean
    IntakeWorker intakeWorker(IntakeService intake) {
        return new IntakeWorker(intake);
    }

    @Bean
    KnowledgeSearch knowledgeSearch(SearchRepository repository, KnowledgeCatalog catalog, SearchTerms terms,
                                    EmbeddingPort embeddings, Clock clock) {
        return new KnowledgeSearch(repository, catalog, terms, embeddings, clock);
    }

    @Bean
    DocumentParser documentParser(@Value("${HARNESS_OCR_COMMAND:tesseract}") String command,
                                  @Value("${HARNESS_OCR_LANGUAGES:chi_sim+eng}") String languages) {
        return new FileDocumentParser(new TesseractOcr(command, languages));
    }

    @Bean
    IngestWorker ingestWorker(KnowledgeCatalog catalog, DocumentObjectStore objects,
                              DocumentParser parser, SearchTerms terms, EmbeddingPort embeddings, Environment environment,
                              @Value("${harness.ingest.rule-hints-enabled:true}") boolean enabled) {
        var entries = enabled ? Binder.get(environment).bind("harness.ingest.rule-hints",
                Bindable.listOf(RuleHint.class)).orElse(List.of()) : List.<RuleHint>of();
        var patterns = entries.stream().map(entry -> new DocumentIngestion.RulePattern(entry.key(), entry.unit(),
                Pattern.compile(entry.expression()))).toList();
        return new IngestWorker(new DocumentIngestion(catalog, objects, parser, terms, embeddings, patterns));
    }

    record RuleHint(String key, String unit, String expression) {
    }

    record IngestWorker(DocumentIngestion ingestion) {

        @Scheduled(fixedDelayString = "${harness.ingest.poll-delay-ms:500}")
        public void ingest() {
            ingestion.runNext();
        }
    }

    record IntakeWorker(IntakeService intake) {
        @Scheduled(fixedDelayString = "${harness.ingest.poll-delay-ms:500}")
        public void preprocess() {
            intake.runNext();
        }
    }
}
