package com.videotrace.upload;

import io.minio.ComposeObjectArgs;
import io.minio.ComposeSource;
import io.minio.GetBucketLifecycleArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.RemoveObjectsArgs;
import io.minio.Result;
import io.minio.SetBucketLifecycleArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.DeleteError;
import io.minio.messages.DeleteObject;
import io.minio.messages.Expiration;
import io.minio.messages.LifecycleConfiguration;
import io.minio.messages.LifecycleRule;
import io.minio.messages.RuleFilter;
import io.minio.messages.Status;
import jakarta.annotation.PostConstruct;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.DigestUtils;
import org.springframework.web.multipart.MultipartFile;

@Component
class UploadObjects {
    private static final Logger log = LoggerFactory.getLogger(UploadObjects.class);
    private final MinioClient client;
    private final String bucket;

    UploadObjects(MinioClient client, @Value("${videotrace.bucket}") String bucket) {
        this.client = client;
        this.bucket = bucket;
    }

    @PostConstruct
    void expireAbandonedParts() throws Exception {
        String ruleId = "videotrace-expire-temporary-chunks";
        List<LifecycleRule> rules = new ArrayList<>();
        try {
            LifecycleConfiguration config = client.getBucketLifecycle(
                    GetBucketLifecycleArgs.builder().bucket(bucket).build());
            if (config != null && config.rules() != null) rules.addAll(config.rules());
        } catch (ErrorResponseException error) {
            if (!"NoSuchLifecycleConfiguration".equals(error.errorResponse().code())) throw error;
        }
        if (rules.stream().anyMatch(rule -> ruleId.equals(rule.id()))) return;
        rules.add(new LifecycleRule(Status.ENABLED, null, new Expiration((ZonedDateTime) null, 7, null),
                new RuleFilter("chunks/"), ruleId, null, null, null));
        client.setBucketLifecycle(SetBucketLifecycleArgs.builder().bucket(bucket)
                .config(new LifecycleConfiguration(rules)).build());
    }

    void put(String identifier, int index, MultipartFile file) throws Exception {
        try (InputStream source = file.getInputStream()) {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(part(identifier, index))
                    .stream(source, file.getSize(), -1).contentType("application/octet-stream").build());
        }
    }

    String putAndVerify(String identifier, Path file, String previousKey) throws Exception {
        String key = sourceKey(identifier, previousKey);
        try (InputStream source = Files.newInputStream(file)) {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(key)
                    .stream(source, Files.size(file), -1).contentType("application/octet-stream").build());
        }
        return verify(identifier, key);
    }

    String composeAndVerify(String identifier, int count, String previousKey) throws Exception {
        List<ComposeSource> sources = IntStream.range(0, count)
                .mapToObj(i -> ComposeSource.builder().bucket(bucket).object(part(identifier, i)).build()).toList();
        String key = sourceKey(identifier, previousKey);
        client.composeObject(ComposeObjectArgs.builder().bucket(bucket).object(key).sources(sources).build());
        return verify(identifier, key);
    }

    private String verify(String identifier, String key) throws Exception {
        // A multipart ETag is not the digest of the whole object.
        try (InputStream input = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            if (identifier.equals(DigestUtils.md5DigestAsHex(input))) return key;
        }
        client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
        return null;
    }

    static String sourceKey(String identifier, String previousKey) {
        // Retrying a failed DB publication uses the same destination. A delayed DELETE of the old key cannot hit it.
        String base = "videos/" + identifier;
        return previousKey == null ? base : base + "-" + UUID.nameUUIDFromBytes(previousKey.getBytes(StandardCharsets.UTF_8));
    }

    void removeSource(String key) throws Exception {
        var versions = client.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix(key)
                .recursive(true).includeVersions(true).build());
        for (var entry : versions) {
            var object = entry.get();
            if (!key.equals(object.objectName())) continue;
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key)
                    .versionId(object.versionId()).build());
        }
    }

    void cleanupParts(String identifier, int count) {
        List<DeleteObject> parts = IntStream.range(0, count)
                .mapToObj(i -> new DeleteObject(part(identifier, i))).toList();
        try {
            for (Result<DeleteError> result : client.removeObjects(
                    RemoveObjectsArgs.builder().bucket(bucket).objects(parts).build())) {
                DeleteError error = result.get();
                log.warn("Temporary object cleanup failed for {}: {}", error.objectName(), error.message());
            }
        } catch (Exception e) {
            log.warn("Temporary object cleanup failed for {}", identifier, e);
        }
    }

    private String part(String identifier, int index) {
        return "chunks/" + identifier + "/" + index;
    }
}
