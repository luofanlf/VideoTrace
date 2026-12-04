package com.videotrace;

import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.errors.ErrorResponseException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class VideoTraceApplication {
    public static void main(String[] args) {
        SpringApplication.run(VideoTraceApplication.class, args);
    }

    @Bean
    MinioClient minio(@Value("${videotrace.storage-endpoint}") String endpoint,
                      @Value("${videotrace.storage-user}") String user,
                      @Value("${videotrace.storage-password}") String password,
                      @Value("${videotrace.bucket}") String bucket) throws Exception {
        MinioClient client = MinioClient.builder().endpoint(endpoint).credentials(user, password).build();
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
            try {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            } catch (ErrorResponseException error) {
                if (!"BucketAlreadyOwnedByYou".equals(error.errorResponse().code())) throw error;
            }
        }
        return client;
    }
}
