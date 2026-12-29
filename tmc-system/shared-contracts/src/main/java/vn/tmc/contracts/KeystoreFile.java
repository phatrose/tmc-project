package vn.tmc.contracts;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;

/** Mục 8: ghi file khóa nguyên tử với quyền chặt (dir 0700, file 0600). */
public final class KeystoreFile {
    private KeystoreFile() {}

    public static void writeAtomically(Path path, byte[] content) throws IOException {
        Path parent = path.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
            tightenDir(parent);
        }
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp." + UUID.randomUUID());
        try {
            try {
                Files.createFile(tmp, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")));
            } catch (UnsupportedOperationException e) {
                Files.createFile(tmp);
            }
            Files.write(tmp, content);
            tighten(tmp);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            tighten(path);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static void tighten(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignored) {
            file.toFile().setReadable(false, false);
            file.toFile().setReadable(true, true);
            file.toFile().setWritable(false, false);
            file.toFile().setWritable(true, true);
        }
    }

    public static void tightenDir(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (Exception ignored) {
            // Windows NTFS / volume đã giới hạn bởi Docker; không chặn khởi động.
        }
    }
}
