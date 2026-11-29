package com.leads.storage;

import java.io.InputStream;
import java.nio.file.Path;

/**
 * Module 03 P2 (Step 6.4): where the app keeps files it creates (tenant exports now; logos and media later).
 * {@code app.storage.type}: {@code local} (default: a folder on the server, so the live WAR keeps working) or
 * {@code s3} (any S3-compatible store: SeaweedFS on staging, AWS S3 / R2 in production). Keys are relative paths
 * such as {@code org/42/exports/7.zip}; every tenant file lives under {@code org/{id}/}.
 *
 * <p>Calls may be network calls (S3): never call them with a database transaction open (CLAUDE.md hard rule 2).
 */
public interface FileStore {

    void put(String key, Path file, String contentType);

    /** The stored bytes; the caller closes the stream. Throws {@link java.util.NoSuchElementException} if absent. */
    InputStream get(String key);

    void delete(String key);

    /** Deletes every file whose key starts with {@code prefix} (e.g. {@code org/42/} when a tenant is purged). */
    void deletePrefix(String prefix);

    static String checkKey(String key) {
        if (key == null || key.isBlank() || key.startsWith("/") || key.contains("..") || key.contains("\\")
                || !key.matches("[A-Za-z0-9._/\\-]+")) throw new IllegalArgumentException("Invalid storage key: " + key);
        return key;
    }
}
