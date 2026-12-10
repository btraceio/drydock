package app.drydock.process;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * Owner-only permissions for the files and directories Drydock keeps
 * credentials, tokens and private state in, on every OS.
 *
 * <p>A POSIX filesystem gets the mode explicitly ({@code rw-------} for a
 * file, {@code rwx------} for a directory) instead of whatever the umask
 * allows. Any other filesystem gets no attribute at all: Windows' NTFS
 * rejects a {@code posix:permissions} attribute with
 * {@link UnsupportedOperationException}, which used to fail the write
 * outright (a session launched without its MCP config, so no Drydock tools).
 * There, files under the user's profile already inherit an ACL that grants
 * only the user, SYSTEM and Administrators, which is the equivalent the
 * platform offers.</p>
 */
public final class OwnerOnlyFiles {

    /** A private file: read and write for the owner only. */
    public static final String FILE = "rw-------";
    /** A private directory: the owner may list, enter and write it; nobody else may do anything. */
    public static final String DIRECTORY = "rwx------";

    private OwnerOnlyFiles() {
    }

    /** Whether {@code path}'s filesystem understands POSIX permissions. */
    public static boolean posix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /**
     * The creation attributes that give a new {@code path} the POSIX
     * {@code permissions} (e.g. {@link #FILE}), or none on a filesystem
     * without POSIX permissions. Pass to {@code Files.createFile},
     * {@code createDirectory}, {@code createDirectories} or
     * {@code createTempFile}.
     */
    public static FileAttribute<?>[] attributes(Path path, String permissions) {
        return posix(path)
                ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))}
                : new FileAttribute<?>[0];
    }

    /**
     * Sets {@code path}'s POSIX {@code permissions}, for a file or directory
     * that already exists; does nothing on a filesystem without them.
     */
    public static void apply(Path path, String permissions) throws IOException {
        if (posix(path)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        }
    }
}
