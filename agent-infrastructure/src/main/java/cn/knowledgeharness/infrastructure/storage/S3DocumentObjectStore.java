package cn.knowledgeharness.infrastructure.storage;

import cn.knowledgeharness.knowledge.storage.DocumentObjectStore;
import cn.knowledgeharness.knowledge.storage.ObjectStorageUnavailableException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Optional;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

final class S3DocumentObjectStore implements DocumentObjectStore {

    private final S3Client client;
    private final String bucket;

    S3DocumentObjectStore(S3Client client, String bucket) {
        this.client = client;
        this.bucket = bucket;
    }

    @Override
    public boolean putIfAbsent(String key, Path file, String mediaType) {
        try {
            client.putObject(request -> request.bucket(bucket)
                    .key(key)
                    .contentType(mediaType)
                    .ifNoneMatch("*"), RequestBody.fromFile(file));
            return true;
        } catch (S3Exception exception) {
            if (exception.statusCode() == 412) {
                return false;
            }
            throw new ObjectStorageUnavailableException(exception);
        } catch (SdkException exception) {
            throw new ObjectStorageUnavailableException(exception);
        }
    }

    @Override
    public Optional<InputStream> open(String key) {
        try {
            return Optional.of(client.getObject(request -> request.bucket(bucket).key(key)));
        } catch (NoSuchKeyException exception) {
            return Optional.empty();
        } catch (SdkException exception) {
            throw new ObjectStorageUnavailableException(exception);
        }
    }
}
