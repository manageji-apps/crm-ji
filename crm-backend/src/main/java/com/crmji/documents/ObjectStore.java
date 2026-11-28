package com.crmji.documents;

import java.io.IOException;
import java.io.InputStream;

/** Object storage abstraction. The default adapter writes to the local disk; MinIO / S3 adapters implement the same contract. */
public interface ObjectStore {
    void put(String key, byte[] content) throws IOException;
    InputStream get(String key) throws IOException;
}
