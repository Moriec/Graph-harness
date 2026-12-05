package dev.graphharness;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;

final class ServiceDataDirectory implements AutoCloseable {
    private final Path directory;
    private final FileChannel lock;

    private ServiceDataDirectory(Path directory, FileChannel lock) {
        this.directory = directory;
        this.lock = lock;
    }

    static ServiceDataDirectory acquire(String configuredPath) throws IOException {
        var path = Path.of(configuredPath);
        var directory = path.getFileSystem().supportedFileAttributeViews().contains("posix")
            ? Files.createDirectories(path, PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")))
            : Files.createDirectories(path);
        directory = directory.toRealPath();
        var channel = FileChannel.open(directory.resolve("service.lock"),
            StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() == null) {
                throw new IOException("Service data directory is already in use: " + directory);
            }
            Files.deleteIfExists(directory.resolve("service.port"));
            return new ServiceDataDirectory(directory, channel);
        } catch (IOException | RuntimeException error) {
            channel.close();
            throw error;
        }
    }

    Path resolve(String name) {
        return directory.resolve(name);
    }

    void publishPort(int port) throws IOException {
        var temporary = Files.createTempFile(directory, "service-port-", ".tmp");
        try {
            Files.writeString(temporary, Integer.toString(port));
            Files.move(temporary, resolve("service.port"), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Override
    public void close() throws IOException {
        if (lock.isOpen()) {
            try {
                Files.deleteIfExists(resolve("service.port"));
            } finally {
                lock.close();
            }
        }
    }
}
