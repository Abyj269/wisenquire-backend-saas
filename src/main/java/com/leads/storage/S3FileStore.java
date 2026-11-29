package com.leads.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.NoSuchElementException;

/**
 * {@link FileStore} on any S3-compatible service ({@code app.storage.type=s3}): SeaweedFS on staging, AWS S3 or
 * Cloudflare R2 in production. Settings: {@code app.storage.s3.endpoint} (empty = AWS), {@code region},
 * {@code bucket}, {@code access-key}, {@code secret-key}, {@code path-style} (true for SeaweedFS/MinIO).
 */
@Component
@ConditionalOnProperty(name = "app.storage.type", havingValue = "s3")
public class S3FileStore implements FileStore, AutoCloseable {

    private final S3Client s3;
    private final String bucket;

    public S3FileStore(@Value("${app.storage.s3.endpoint:}") String endpoint,
                       @Value("${app.storage.s3.region:us-east-1}") String region,
                       @Value("${app.storage.s3.bucket}") String bucket,
                       @Value("${app.storage.s3.access-key}") String accessKey,
                       @Value("${app.storage.s3.secret-key}") String secretKey,
                       @Value("${app.storage.s3.path-style:true}") boolean pathStyle) {
        var builder = S3Client.builder()
                .region(Region.of(region))
                .httpClient(UrlConnectionHttpClient.create())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                // Plain uploads: no "aws-chunked" streaming signatures and no default trailing checksums (SDK 2.30+).
                // Many S3-compatible stores (SeaweedFS on staging, older MinIO) store that framing as part of the
                // file, which corrupted exports (found on staging, Step 6.4).
                .requestChecksumCalculation(software.amazon.awssdk.core.checksums.RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(software.amazon.awssdk.core.checksums.ResponseChecksumValidation.WHEN_REQUIRED)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle).chunkedEncodingEnabled(false).build());
        if (endpoint != null && !endpoint.isBlank()) builder.endpointOverride(URI.create(endpoint));
        this.s3 = builder.build();
        this.bucket = bucket;
    }

    @Override public void put(String key, Path file, String contentType) {
        s3.putObject(PutObjectRequest.builder().bucket(bucket).key(FileStore.checkKey(key)).contentType(contentType).build(), RequestBody.fromFile(file));
    }

    @Override public InputStream get(String key) {
        try {
            return s3.getObject(GetObjectRequest.builder().bucket(bucket).key(FileStore.checkKey(key)).build());
        } catch (NoSuchKeyException e) {
            throw new NoSuchElementException(key);
        }
    }

    @Override public void delete(String key) {
        s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(FileStore.checkKey(key)).build());
    }

    @Override public void deletePrefix(String prefix) {
        FileStore.checkKey(prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix);
        String token = null;
        do {
            ListObjectsV2Response page = s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).continuationToken(token).build());
            for (S3Object o : page.contents()) s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(o.key()).build());
            token = Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
        } while (token != null);
    }

    @Override public void close() { s3.close(); }
}
