package com.myshop.backup;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

/** Switch the contents of a bind mount without renaming its mount point. */
final class RestoreMedia implements AutoCloseable {
    private final Path mount, staging, incoming, previous;
    private final List<Path> displaced = new ArrayList<>(), installed = new ArrayList<>();
    private boolean committed;

    RestoreMedia(Path mount, Path source) throws IOException {
        this.mount = mount.toRealPath();
        staging = Files.createTempDirectory(this.mount, ".restore-", privateMode());
        incoming = staging.resolve("incoming");
        previous = staging.resolve("previous");
        try {
            Files.createDirectory(previous);
            Files.walkFileTree(source, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    Files.createDirectory(incoming.resolve(source.relativize(dir)),
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-x---")));
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                    Path copied = Files.copy(path, incoming.resolve(source.relativize(path)));
                    Files.setPosixFilePermissions(copied, PosixFilePermissions.fromString("rw-r-----"));
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException failure) { remove(staging); throw failure; }
    }
    void install() throws IOException {
        for (Path old : children(mount)) {
            if (old.equals(staging)) continue;
            Files.move(old, previous.resolve(old.getFileName()), StandardCopyOption.ATOMIC_MOVE);
            displaced.add(old.getFileName());
        }
        for (Path next : children(incoming)) {
            Files.move(next, mount.resolve(next.getFileName()), StandardCopyOption.ATOMIC_MOVE);
            installed.add(next.getFileName());
        }
    }
    void commit() { committed = true; }
    @Override public void close() throws IOException {
        if (!committed) {
            for (Path name : installed) Files.move(mount.resolve(name), incoming.resolve(name), StandardCopyOption.ATOMIC_MOVE);
            for (Path name : displaced) Files.move(previous.resolve(name), mount.resolve(name), StandardCopyOption.ATOMIC_MOVE);
        }
        remove(staging);
    }
    static FileAttribute<?> privateMode() {
        return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
    }
    private static List<Path> children(Path dir) throws IOException {
        try (var entries = Files.list(dir)) { return entries.toList(); }
    }
    static void remove(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                Files.delete(path); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir); return FileVisitResult.CONTINUE;
            }
        });
    }
}
