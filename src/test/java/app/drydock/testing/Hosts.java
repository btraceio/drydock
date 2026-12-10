package app.drydock.testing;

import app.drydock.process.OwnerOnlyFiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Assumptions for tests whose fixture or subject only exists on some hosts,
 * and the host's spelling of fixture paths written as POSIX paths.
 *
 * <p>A test that needs one skips with the reason instead of failing on a host
 * that cannot run it, so a Windows run tells real failures apart from
 * fixtures that were never portable. Nothing here weakens what a test
 * asserts where it does run.</p>
 */
public final class Hosts {

    private Hosts() {
    }

    /** A JSON string whose whole value is a POSIX absolute path. */
    private static final Pattern JSON_POSIX_PATH = Pattern.compile("\"(/[A-Za-z0-9._/-]*)\"");

    /**
     * {@code json} with every string value that is a POSIX absolute path
     * ({@code "/tmp/repo"}) spelled as that path's absolute form on this host,
     * JSON-escaped: {@code "C:\\tmp\\repo"} on Windows, where the POSIX
     * spelling is not absolute and a decoder rightly refuses it. Unchanged on
     * macOS and Linux. For fixtures that persist local paths, so the JSON
     * matches what the code under test writes for {@code Path.of("/tmp/repo")
     * .toAbsolutePath()}.
     */
    public static String hostJson(String json) {
        Matcher matcher = JSON_POSIX_PATH.matcher(json);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String host = Path.of(matcher.group(1)).toAbsolutePath().toString()
                    .replace("\\", "\\\\");
            matcher.appendReplacement(out, Matcher.quoteReplacement("\"" + host + "\""));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** Whether this JVM runs on Windows. */
    public static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /**
     * A double quote where this host's file names may hold one, else nothing:
     * Windows forbids {@code "} in a file name, so a fixture path built with
     * it cannot exist there. A test of quote escaping spells its path with
     * this and keeps the rest of the case, the single quote included.
     */
    public static String fileNameQuote() {
        return windows() ? "" : "\"";
    }

    /**
     * Skips a test that executes a POSIX shell script or tool ({@code /bin/sh}, {@code /bin/cat}, a
     * {@code #!} fake executable, a generated wrapper): Windows cannot start
     * one.
     */
    public static void assumePosixShell() {
        assumeFalse(windows(), "runs a POSIX shell script or /bin tool, which Windows does not have");
    }

    /**
     * The path the IDE's VFS reports for {@code path}. On Windows the JDK's
     * temp directory is an 8.3 short name ({@code LONGFI~1}) while the VFS
     * names files by their long names, so a root compared against VFS paths
     * must be spelt long too. Identity elsewhere.
     */
    public static Path longName(Path path) throws IOException {
        return windows() ? path.toRealPath() : path;
    }

    /**
     * Skips a test that runs a box-side helper (a python3 or sh program that
     * Drydock ships to the remote Linux box) locally: it is written for that
     * box, not for this host.
     */
    public static void assumeBoxHelperRuns() {
        assumeFalse(windows(), "runs a box-side helper (python3 or sh), which only ever runs on the Linux box");
    }

    /**
     * Skips a test of something that only runs on a POSIX host, saying
     * {@code why}: a box-side helper (python3, sh) exercised locally, or a
     * feature the product itself turns off elsewhere.
     */
    public static void assumePosixHost(String why) {
        assumeFalse(windows(), why);
    }

    /**
     * Skips a test of a feature that only exists where host paths are POSIX
     * paths, saying {@code why} it does not apply to this host.
     */
    public static void assumePosixPaths(String why) {
        assumeFalse(windows(), why);
    }

    /**
     * Skips a test that creates a symbolic link where this host refuses one
     * (Windows without Developer Mode or the symlink privilege).
     */
    public static void assumeSymlinks(Path directory) {
        assumeTrue(symlinksSupported(directory), "this host may not create symbolic links");
    }

    /**
     * Whether a symbolic link can be created in {@code directory}, probed by
     * creating and removing one. For JUnit 3 platform tests, which cannot use
     * an assumption and opt out through {@code shouldRunTest()} instead.
     */
    public static boolean symlinksSupported(Path directory) {
        Path probe = directory.resolve("symlink-probe-" + UUID.randomUUID());
        boolean created;
        try {
            Files.createSymbolicLink(probe, directory);
            created = true;
        } catch (IOException | UnsupportedOperationException e) {
            created = false;
        }
        try {
            Files.deleteIfExists(probe);
        } catch (IOException ignored) {
            // A probe link that cannot be removed leaves only an empty link in a test's temporary directory.
        }
        return created;
    }

    /**
     * Whether files in the JVM's temporary directory carry POSIX permissions:
     * the JUnit 3 counterpart of {@code assumeTrue(OwnerOnlyFiles.posix(dir))}.
     */
    public static boolean posixPermissions() {
        return OwnerOnlyFiles.posix(Path.of(System.getProperty("java.io.tmpdir")));
    }

    /** {@link #symlinksSupported(Path)} in the JVM's temporary directory. */
    public static boolean symlinksSupported() {
        return symlinksSupported(Path.of(System.getProperty("java.io.tmpdir")));
    }
}
