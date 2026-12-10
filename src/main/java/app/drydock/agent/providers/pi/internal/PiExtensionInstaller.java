package app.drydock.agent.providers.pi.internal;

import app.drydock.process.OwnerOnlyFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Objects;

/**
 * Writes an extension pi loads with {@code -e} -- native MCP registration
 * ({@link PiMcpExtensionSource#SOURCE}, {@code <stateDirectory>/pi/drydock-mcp.ts}),
 * eval routing ({@link PiEvalExtensionSource#SOURCE}), or the one-shot initial prompt
 * ({@link PiInitialPromptExtensionSource#SOURCE},
 * {@code drydock-initial-prompt.ts}) -- where the Pi launch command points
 * {@code -e}.
 *
 * <p>Modelled on {@code McpConfigWriter}, not on {@code ClaudeHookInstaller}:
 * the latter is a plain {@code Files.writeString} under the umask. The write
 * is temp-file-plus-rename because a second tab launching while a first is
 * {@code jiti}-loading this path would otherwise read a truncated file, and
 * the failure would be an intermittent, unreproducible loss of every drydock
 * tool in that tab.</p>
 *
 * <p>The file holds no secret, but a {@code -e} path loads with no trust
 * prompt, which makes it arbitrary code execution in every Pi tab — so both
 * it and its directory are owner-only.</p>
 *
 * <p>Performs filesystem I/O; call off the UI thread
 * (AGENTS.md).</p>
 */
public final class PiExtensionInstaller {

    private final Path stateDirectory;
    private final String fileName;
    private final String source;

    /** Native MCP registration, {@code drydock-mcp.ts}. */
    public PiExtensionInstaller(Path stateDirectory) {
        this(stateDirectory, "drydock-mcp.ts", PiMcpExtensionSource.SOURCE);
    }

    private PiExtensionInstaller(Path stateDirectory, String fileName, String source) {
        this.stateDirectory = Objects.requireNonNull(stateDirectory, "stateDirectory");
        this.fileName = fileName;
        this.source = source;
    }

    /** Eval-account routing, independent of MCP. */
    public static PiExtensionInstaller eval(Path stateDirectory) {
        return new PiExtensionInstaller(stateDirectory, "drydock-eval.ts", PiEvalExtensionSource.SOURCE);
    }

    /** The one-shot initial-prompt submitter, {@code drydock-initial-prompt.ts}. */
    public static PiExtensionInstaller initialPrompt(Path stateDirectory) {
        return new PiExtensionInstaller(
                stateDirectory, "drydock-initial-prompt.ts", PiInitialPromptExtensionSource.SOURCE);
    }

    /** Activity reporting, {@code drydock-activity.ts}. */
    public static PiExtensionInstaller activity(Path stateDirectory) {
        return new PiExtensionInstaller(stateDirectory, "drydock-activity.ts", PiActivityExtensionSource.SOURCE);
    }

    /** The editor-ask turn-evidence extension, installed per Q&A launch. */
    public static PiExtensionInstaller editorAsk(Path stateDirectory) {
        return new PiExtensionInstaller(
                stateDirectory, PiEditorAskExtensionSource.FILE_NAME, PiEditorAskExtensionSource.SOURCE);
    }

    /** Where the extension lives, whether or not it has been written yet. */
    private Path extensionFile() {
        return stateDirectory.resolve("pi").resolve(fileName);
    }

    /** Writes (or rewrites) the extension, returning its path. */
    public Path install() throws IOException {
        Path directory = extensionFile().getParent();
        Files.createDirectories(directory.getParent());
        try {
            Files.createDirectory(directory, OwnerOnlyFiles.attributes(directory, OwnerOnlyFiles.DIRECTORY));
        } catch (FileAlreadyExistsException existing) {
            OwnerOnlyFiles.apply(directory, OwnerOnlyFiles.DIRECTORY);
        }
        Path target = extensionFile();
        writeAtomically(target, source);
        return target;
    }

    /**
     * Temp-file-plus-rename, with a per-call temp name so two concurrent
     * installs cannot delete each other's in-progress file. Both the temp file
     * and the target are owner-only from creation, since setting permissions
     * afterwards would leave a readable window.
     */
    private static void writeAtomically(Path target, String content) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + "." + ProcessHandle.current().pid()
                + "." + Thread.currentThread().threadId() + ".tmp");
        Files.deleteIfExists(temp);
        Files.createFile(temp, OwnerOnlyFiles.attributes(temp, OwnerOnlyFiles.FILE));
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                moveReplacing(temp, target);
            } catch (AtomicMoveNotSupportedException atomicUnsupported) {
                // temp and target are siblings in the same directory, hence the same filesystem,
                // so ATOMIC_MOVE is supported on anything real and this fallback is unreachable
                // in practice. McpConfigWriter, the model for this class, writes one file per
                // session id so no two writers contend for one target and a torn read is not
                // reachable there. This installer has a single shared target that concurrent
                // launches all write, so the hazard is live: we must not fall through to a
                // non-atomic move on any error other than the atomicity being unsupported.
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException writeOrMoveFailure) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException cleanupFailure) {
                writeOrMoveFailure.addSuppressed(cleanupFailure);
            }
            throw writeOrMoveFailure;
        }
    }

    /** How many times an atomic replace refused as access denied is tried before the refusal stands. */
    private static final int REPLACE_ATTEMPTS = 20;

    /** Only Windows refuses a concurrent replace; elsewhere access denied is final at once. */
    private static final boolean RETRY_DENIED_REPLACE =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    /**
     * The atomic replace, tried again while Windows refuses it as access
     * denied. POSIX {@code rename} replaces a target that another writer is
     * replacing at the same moment; Windows' {@code MoveFileEx} refuses with
     * {@code ERROR_ACCESS_DENIED} while the target is open or mid-replace, so
     * eight concurrent launches failed most of their installs there. Every
     * writer writes the same bytes, so waiting out the other writer's
     * replace and then replacing again is correct. A refusal that outlasts
     * the bounded retries is a real one (a read-only target) and propagates.
     */
    private static void moveReplacing(Path temp, Path target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (AccessDeniedException denied) {
                if (!RETRY_DENIED_REPLACE || attempt >= REPLACE_ATTEMPTS) {
                    throw denied;
                }
                try {
                    Thread.sleep(5L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw denied;
                }
            }
        }
    }
}
