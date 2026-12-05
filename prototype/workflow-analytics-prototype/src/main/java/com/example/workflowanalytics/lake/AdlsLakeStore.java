package com.example.workflowanalytics.lake;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.util.BinaryData;
import com.azure.identity.DefaultAzureCredentialBuilder;
import com.azure.storage.file.datalake.DataLakeFileClient;
import com.azure.storage.file.datalake.DataLakeFileSystemClient;
import com.azure.storage.file.datalake.DataLakeServiceClientBuilder;
import com.azure.storage.file.datalake.models.DataLakeStorageException;
import com.azure.storage.file.datalake.models.ListPathsOptions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

/**
 * The lake on ADLS Gen2. Shared-key access is disabled on the account, so authentication is Entra ID only.
 * A write uploads to a dot-prefixed temporary file and renames it into place; with a hierarchical namespace
 * the rename is atomic, so a reader sees the old file or the new one.
 */
@Component
@ConditionalOnProperty(name = "lake.type", havingValue = "adls")
public class AdlsLakeStore implements LakeStore {

    private static final Logger LOG = LoggerFactory.getLogger(AdlsLakeStore.class);

    private final DataLakeFileSystemClient fileSystem;
    private final String prefix;

    public AdlsLakeStore(@Value("${adls.endpoint}") String endpoint, @Value("${adls.filesystem}") String filesystem,
            @Value("${adls.prefix:}") String prefix, @Value("${adls.token-file:}") String tokenFile) {
        this.fileSystem = new DataLakeServiceClientBuilder().endpoint(endpoint).credential(credential(tokenFile))
                .buildClient().getFileSystemClient(filesystem);
        String p = prefix.strip().replaceAll("^/+|/+$", "");
        this.prefix = p.isEmpty() ? "" : p + "/";
        LOG.info("Lake is ADLS Gen2: {}{}/{}", endpoint, filesystem, this.prefix);
    }

    /**
     * In a container there is no signed-in developer, so the host can hand over a token in a file that it
     * refreshes (scripts/start-e2e.ps1). Without one, the usual chain applies: managed identity, environment, CLI.
     */
    private static TokenCredential credential(String tokenFile) {
        if (tokenFile != null && !tokenFile.isBlank() && Files.isReadable(Path.of(tokenFile))) {
            Path file = Path.of(tokenFile);
            // A short lifetime makes the SDK read the file again, so a refreshed token is picked up.
            return request -> Mono.fromCallable(
                    () -> new AccessToken(Files.readString(file).strip(), OffsetDateTime.now().plusMinutes(6)));
        }
        return new DefaultAzureCredentialBuilder().build();
    }

    @Override
    public List<String> list(String path) {
        return files(path).stream().map(LakeFile::path).toList();
    }

    @Override
    public List<LakeFile> files(String path) {
        try {
            String from = (prefix + path).replaceAll("/+$", "");
            return fileSystem.listPaths(new ListPathsOptions().setPath(from.isEmpty() ? null : from).setRecursive(true), null)
                    .stream()
                    .filter(item -> !Boolean.TRUE.equals(item.isDirectory()))
                    .map(item -> new LakeFile(item.getName().substring(prefix.length()), item.getContentLength(),
                            item.getLastModified().toInstant()))
                    .filter(file -> !file.path().substring(file.path().lastIndexOf('/') + 1).startsWith("."))
                    .sorted(Comparator.comparing(LakeFile::path))
                    .toList();
        } catch (DataLakeStorageException e) {
            if (e.getStatusCode() == 404) {
                return List.of();
            }
            throw e;
        }
    }

    @Override
    public byte[] read(String path) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        fileSystem.getFileClient(prefix + path).read(out);
        return out.toByteArray();
    }

    @Override
    public void writeAtomic(String path, byte[] content) {
        String target = prefix + path;
        int slash = target.lastIndexOf('/');
        String tmp = target.substring(0, slash + 1) + "." + target.substring(slash + 1) + "." + UUID.randomUUID()
                + ".tmp";
        DataLakeFileClient file = fileSystem.getFileClient(tmp);
        try {
            file.upload(BinaryData.fromBytes(content), true);
            file.rename(null, target); // replaces an existing target
        } catch (RuntimeException e) {
            try {
                file.deleteIfExists();
            } catch (RuntimeException ignored) {
                // the original failure is the one worth reporting
            }
            throw e;
        }
    }

    @Override
    public boolean exists(String path) {
        return fileSystem.getFileClient(prefix + path).exists();
    }

    @Override
    public void delete(String path) {
        fileSystem.getFileClient(prefix + path).deleteIfExists();
    }

    @Override
    public void deleteAll() {
        throw new UnsupportedOperationException("Refusing to empty an ADLS Gen2 filesystem from the application");
    }

}
