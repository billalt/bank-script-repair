package local.bankscriptrepair.ngwi.worker.artifact;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

/** Owns the private staged copies until the loader finishes using them. */
public final class VerifiedBundle implements AutoCloseable {
    private final Path directory;
    private final List<Path> classpath;

    VerifiedBundle(Path directory, List<Path> classpath) {
        this.directory = directory;
        this.classpath = List.copyOf(classpath);
    }

    public List<Path> classpath() {
        return classpath;
    }

    @Override
    public void close() throws ArtifactVerificationException {
        try {
            deleteStagingDirectory(directory);
        } catch (IOException error) {
            throw new ArtifactVerificationException(ArtifactVerificationException.Code.CLEANUP_FAILED);
        }
    }

    static void deleteStagingDirectory(Path directory) throws IOException {
        try {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                    if (error != null) {
                        throw error;
                    }
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (NoSuchFileException error) {
            if (!directory.equals(Path.of(error.getFile()))) {
                throw error;
            }
        }
    }
}
