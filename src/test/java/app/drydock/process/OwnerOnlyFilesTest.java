package app.drydock.process;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OwnerOnlyFilesTest {

    @TempDir
    Path dir;

    @Test
    void attributesAreEmptyExactlyWhenTheFilesystemIsNotPosix() {
        assertEquals(!OwnerOnlyFiles.posix(dir), OwnerOnlyFiles.attributes(dir, OwnerOnlyFiles.FILE).length == 0);
    }

    @Test
    void createFileWithTheAttributesSucceedsAndIsOwnerOnlyOnPosix() throws IOException {
        Path file = dir.resolve("secret");
        Files.createFile(file, OwnerOnlyFiles.attributes(file, OwnerOnlyFiles.FILE));
        assertTrue(Files.exists(file));
        if (OwnerOnlyFiles.posix(file)) {
            assertEquals(OwnerOnlyFiles.FILE, PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        }
    }

    @Test
    void createDirectoryWithTheAttributesSucceedsAndIsOwnerOnlyOnPosix() throws IOException {
        Path sub = dir.resolve("private");
        Files.createDirectory(sub, OwnerOnlyFiles.attributes(sub, OwnerOnlyFiles.DIRECTORY));
        assertTrue(Files.isDirectory(sub));
        if (OwnerOnlyFiles.posix(sub)) {
            assertEquals(OwnerOnlyFiles.DIRECTORY, PosixFilePermissions.toString(Files.getPosixFilePermissions(sub)));
        }
    }

    @Test
    void applyTightensAnExistingFileOnPosixAndIsHarmlessElsewhere() throws IOException {
        Path file = Files.createFile(dir.resolve("loose"));
        OwnerOnlyFiles.apply(file, OwnerOnlyFiles.FILE);
        if (OwnerOnlyFiles.posix(file)) {
            assertEquals(OwnerOnlyFiles.FILE, PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        }
    }
}
