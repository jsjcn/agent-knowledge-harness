package cn.knowledgeharness;

import cn.knowledgeharness.knowledge.storage.DocumentObjectStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import software.amazon.awssdk.services.s3.S3Client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIfEnvironmentVariable(named = "HARNESS_INFRA_TEST", matches = "true")
class InfrastructureSmokeTest {

    @Autowired
    JdbcTemplate database;

    @Autowired
    HealthEndpoint health;

    @Autowired
    DocumentObjectStore documents;

    @Autowired
    S3Client s3;

    @Autowired
    StringRedisTemplate redis;

    @Value("${harness.storage.bucket}")
    String bucket;

    @Value("${management.health.redis.enabled}")
    boolean redisEnabled;

    @TempDir
    Path temp;

    @Test
    void appliesMigrationsAndQueriesPgvector() {
        assertThat(health.healthForPath("db").getStatus()).isEqualTo(Status.UP);
        assertThat(database.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                .startsWith("1", "2");
        assertThat(database.queryForList(
                "SELECT extname FROM pg_extension WHERE extname IN ('vector','btree_gist')", String.class))
                .containsExactlyInAnyOrder("vector", "btree_gist");
        assertThat(database.queryForObject(
                "SELECT '[1,0,0]'::vector <=> '[1,0,0]'::vector", Double.class)).isZero();
        assertThat(database.queryForObject(
                "SELECT revision >= 0 FROM knowledge_head WHERE singleton", Boolean.class)).isTrue();
        assertThat(database.queryForObject(
                "SELECT count(*) FROM knowledge_space WHERE scope = 'GLOBAL'", Long.class)).isEqualTo(1L);
    }

    @Test
    void writesPrivateObjectWithoutOverwritingExistingKey() throws IOException {
        assertThat(health.healthForPath("minio").getStatus()).isEqualTo(Status.UP);
        var key = "phase1-tests/" + UUID.randomUUID();
        var file = Files.writeString(temp.resolve("document.txt"), "Phase 1 storage fixture");
        try {
            assertThat(documents.open(key)).isEmpty();
            assertThat(documents.putIfAbsent(key, file, "text/plain")).isTrue();
            Files.writeString(file, "replacement content");
            assertThat(documents.putIfAbsent(key, file, "text/plain")).isFalse();
            try (var stream = documents.open(key).orElseThrow()) {
                assertThat(new String(stream.readAllBytes(), StandardCharsets.UTF_8))
                        .isEqualTo("Phase 1 storage fixture");
            }
        } finally {
            s3.deleteObject(request -> request.bucket(bucket).key(key));
        }
    }

    @Test
    void enabledRedisSupportsRoundTrip() {
        assumeTrue(redisEnabled, "Redis is disabled in this configuration");
        assertThat(health.healthForPath("redis").getStatus()).isEqualTo(Status.UP);
        var key = "phase1-tests:" + UUID.randomUUID();
        try {
            redis.opsForValue().set(key, "ready", Duration.ofMinutes(1));
            assertThat(redis.opsForValue().get(key)).isEqualTo("ready");
        } finally {
            redis.delete(key);
        }
    }
}
