package com.example.workflowanalytics.metadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Reads the column catalogue and the workflow definitions.
 * Stand-in for the metadata resource server: a folder holding catalogue.yaml and definitions/*.yaml.
 */
@Component
public class MetadataSource {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private volatile Path dir;

    public MetadataSource(@Value("${metadata.dir}") String dir) {
        this.dir = Path.of(dir);
    }

    public Path dir() {
        return dir;
    }

    public void setDir(Path dir) {
        this.dir = dir;
    }

    public MetadataSnapshot load() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] catalogueBytes = Files.readAllBytes(dir.resolve("catalogue.yaml"));
            digest.update(catalogueBytes);
            Catalogue catalogue = YAML.readValue(catalogueBytes, Catalogue.class);

            List<WorkflowDefinition> definitions = new ArrayList<>();
            Map<String, String> unreadable = new LinkedHashMap<>();
            List<Path> files;
            try (Stream<Path> s = Files.list(dir.resolve("definitions"))) {
                files = s.filter(p -> p.toString().endsWith(".yaml")).sorted().toList();
            }
            for (Path file : files) {
                byte[] bytes = Files.readAllBytes(file);
                digest.update(file.getFileName().toString().getBytes());
                digest.update(bytes);
                try {
                    definitions.add(parse(bytes));
                } catch (IOException | RuntimeException e) {
                    unreadable.put(file.getFileName().toString(), e.getMessage());
                }
            }
            return new MetadataSnapshot(catalogue, definitions, unreadable, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static WorkflowDefinition parse(byte[] yaml) throws IOException {
        return YAML.readValue(yaml, WorkflowDefinition.class);
    }

    public static Catalogue parseCatalogue(byte[] yaml) throws IOException {
        return YAML.readValue(yaml, Catalogue.class);
    }
}
