package com.leads.storage;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.NoSuchElementException;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 6.4: the S3 file store against a real S3-compatible server (SeaweedFS, the same as staging). A stored file
 * must come back byte for byte (the SDK's default "aws-chunked" uploads once stored their framing in the file).
 */
class S3FileStoreIT {

    private static GenericContainer<?> seaweed;
    private static S3FileStore store;

    @BeforeAll
    static void start() {
        seaweed = new GenericContainer<>("chrislusf/seaweedfs:3.80")
                .withCommand("server", "-s3", "-dir=/data", "-master.volumeSizeLimitMB=64")
                .withExposedPorts(8333)
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
        seaweed.start();
        String endpoint = "http://" + seaweed.getHost() + ":" + seaweed.getMappedPort(8333);
        try (S3Client admin = S3Client.builder().region(Region.US_EAST_1).endpointOverride(URI.create(endpoint))
                .httpClient(UrlConnectionHttpClient.create())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("it", "it-secret")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            for (int i = 0; ; i++) {
                try { admin.createBucket(b -> b.bucket("it-bucket")); break; }
                catch (RuntimeException e) { if (i > 30) throw e; sleep(1000); } // the S3 gateway starts after the port
            }
        }
        store = new S3FileStore(endpoint, "us-east-1", "it-bucket", "it", "it-secret", true);
    }

    @AfterAll
    static void stop() {
        if (store != null) store.close();
        if (seaweed != null) seaweed.stop();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Test
    void aFileComesBackByteForByte() throws Exception {
        byte[] data = new byte[3 * 1024 * 1024 + 17]; // larger than one 128 KB upload chunk
        new Random(42).nextBytes(data);
        Path file = Files.createTempFile("s3-it-", ".zip");
        Files.write(file, data);
        store.put("org/7/exports/1.zip", file, "application/zip");
        try (InputStream in = store.get("org/7/exports/1.zip")) {
            assertArrayEquals(data, in.readAllBytes());
        }
        Files.deleteIfExists(file);
    }

    @Test
    void deletePrefixRemovesOnlyThatTenantsFiles() throws Exception {
        Path file = Files.createTempFile("s3-it-", ".txt");
        Files.writeString(file, "x");
        store.put("org/8/exports/1.zip", file, "application/zip");
        store.put("org/8/exports/2.zip", file, "application/zip");
        store.put("org/80/exports/1.zip", file, "application/zip");
        store.deletePrefix("org/8/");
        assertThrows(NoSuchElementException.class, () -> store.get("org/8/exports/1.zip"));
        assertThrows(NoSuchElementException.class, () -> store.get("org/8/exports/2.zip"));
        try (InputStream in = store.get("org/80/exports/1.zip")) { assertEquals("x", new String(in.readAllBytes())); }
        assertThrows(IllegalArgumentException.class, () -> store.get("org/../etc/passwd"));
        Files.deleteIfExists(file);
    }
}
