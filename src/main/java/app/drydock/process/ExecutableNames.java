package app.drydock.process;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The file names a command name can have in one directory of {@code PATH}.
 *
 * <p>On Unix a command is the bare file name ({@code git}). On Windows the
 * same command is {@code git.exe} (or {@code gh.cmd}, …): the shell finds it
 * by trying every extension in {@code PATHEXT}, and a bare {@code git} file
 * is at best a shell script Windows cannot start. Every PATH lookup goes
 * through {@link #candidates} so a locator finds the tool on any host
 * without knowing which one it runs on.</p>
 */
public final class ExecutableNames {

    /** Windows' own default when {@code PATHEXT} is unset. */
    static final String DEFAULT_PATHEXT = ".COM;.EXE;.BAT;.CMD";

    private ExecutableNames() {
    }

    /** {@link #candidates(Path, String, String, String)} for this JVM's host. */
    public static List<Path> candidates(Path directory, String name) {
        return candidates(directory, name, System.getProperty("os.name", ""), System.getenv("PATHEXT"));
    }

    /**
     * The paths {@code name} may have in {@code directory}, most preferred
     * first (pure). Off Windows: the bare name only. On Windows: the name
     * with each {@code pathext} extension in order (lower-cased; NTFS does
     * not care), then the bare name, so a configured name that already
     * carries its extension still resolves.
     */
    static List<Path> candidates(Path directory, String name, String osName, String pathext) {
        if (!osName.toLowerCase(Locale.ROOT).startsWith("windows")) {
            return List.of(directory.resolve(name));
        }
        List<Path> paths = new ArrayList<>();
        String extensions = pathext == null || pathext.isBlank() ? DEFAULT_PATHEXT : pathext;
        for (String extension : extensions.split(";")) {
            String trimmed = extension.strip();
            if (trimmed.startsWith(".") && trimmed.length() > 1) {
                paths.add(directory.resolve(name + trimmed.toLowerCase(Locale.ROOT)));
            }
        }
        paths.add(directory.resolve(name));
        return List.copyOf(paths);
    }
}
