package com.crmji.documents;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class LocalObjectStore implements ObjectStore {
    private final Path root;
    public LocalObjectStore(@Value("${crm.storage.root:./data/objects}") String root) { this.root = Path.of(root).toAbsolutePath().normalize(); }

    private Path resolve(String key) {
        Path p = root.resolve(key).normalize();
        if (!p.startsWith(root)) throw new IllegalArgumentException("invalid storage key");   // path traversal guard
        return p;
    }
    @Override public void put(String key, byte[] content) throws IOException {
        Path p = resolve(key);
        Files.createDirectories(p.getParent());
        Files.write(p, content);
    }
    @Override public InputStream get(String key) throws IOException { return Files.newInputStream(resolve(key)); }
}
