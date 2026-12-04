package cn.knowledgeharness.infrastructure.storage;

import cn.knowledgeharness.knowledge.storage.DocumentObjectStore;
import java.time.Duration;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.S3Exception;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(StorageProperties.class)
class StorageConfiguration {

    @Bean
    S3Client documentS3Client(StorageProperties properties) {
        return S3Client.builder()
                .endpointOverride(properties.endpoint())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.accessKey(), properties.secretKey())))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(2)))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(8)))
                .build();
    }

    @Bean
    DocumentObjectStore documentObjectStore(S3Client client, StorageProperties properties) {
        return new S3DocumentObjectStore(client, properties.bucket());
    }

    @Bean
    ApplicationRunner initializeDocumentBucket(S3Client client, StorageProperties properties) {
        return args -> {
            try {
                client.headBucket(request -> request.bucket(properties.bucket()));
            } catch (S3Exception exception) {
                if (exception.statusCode() != 404 || !properties.autoCreateBucket()) {
                    throw exception;
                }
                try {
                    client.createBucket(request -> request.bucket(properties.bucket()));
                } catch (BucketAlreadyOwnedByYouException concurrentlyCreated) {
                    client.headBucket(request -> request.bucket(properties.bucket()));
                }
            }
        };
    }

    @Bean
    HealthIndicator minioHealthIndicator(S3Client client, StorageProperties properties) {
        return () -> {
            try {
                client.headBucket(request -> request.bucket(properties.bucket()));
                return Health.up().build();
            } catch (SdkException exception) {
                return Health.down().build();
            }
        };
    }
}
