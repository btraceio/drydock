package app.drydock.testing;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A child process for spawn tests that runs on every host: this JVM's own
 * {@code java} running this class, in place of {@code /bin/cat},
 * {@code /bin/sleep}, {@code /bin/pwd} or a {@code /bin/sh -c} one-liner,
 * none of which Windows has.
 *
 * <p>It depends on the JDK alone and is started with only the test-classes
 * directory on its class path, so the command line stays short (the
 * platform test class path would overflow Windows' 32 KiB limit).</p>
 */
public final class FakeProgram {

    private FakeProgram() {
    }

    /**
     * The argv that runs {@code mode} with {@code args}: {@code cat} copies
     * stdin to stdout until EOF; {@code sleep <seconds>}; {@code pwd} prints
     * the working directory; {@code args} prints each argument on its own
     * line; {@code print <text>} prints the text verbatim, like {@code printf
     * %s}; {@code env <name>} prints that variable's value (nothing when
     * unset); {@code repeat <count> <char>} prints the character that many
     * times; {@code streams <out> <err> <exit>} prints to both streams and
     * exits with the code; {@code steps <step>...} runs {@link #steps} in order.
     */
    public static List<String> command(String mode, String... args) {
        List<String> command = new ArrayList<>(List.of(java(), "-cp", classesDirectory(),
                FakeProgram.class.getName(), mode));
        command.addAll(List.of(args));
        return List.copyOf(command);
    }

    /**
     * {@code stderr} of a child JVM without the launcher's own notices: with
     * {@code JAVA_TOOL_OPTIONS} (or {@code JDK_JAVA_OPTIONS}, {@code
     * _JAVA_OPTIONS}) in the environment, every JVM starts by printing
     * "Picked up ..." to stderr, before the program runs. Nothing the
     * program writes is removed.
     */
    public static String withoutJvmNotices(String stderr) {
        return stderr.lines()
                .filter(line -> !isJvmNotice(line))
                .reduce((a, b) -> a + "\n" + b)
                .orElse("");
    }

    /** Whether {@code line} is one of the launcher notices {@link #withoutJvmNotices} removes. */
    public static boolean isJvmNotice(String line) {
        return line.startsWith("Picked up JAVA_TOOL_OPTIONS:")
                || line.startsWith("Picked up JDK_JAVA_OPTIONS:")
                || line.startsWith("Picked up _JAVA_OPTIONS:")
                || line.startsWith("NOTE: Picked up JDK_JAVA_OPTIONS:");
    }

    /**
     * The argv of a stand-in agent that runs {@code steps} in order, each
     * {@code name=value} (or a bare name): {@code print=<text>} writes the
     * text with {@code \n}, {@code \r}, {@code \e} (ESC) and {@code \\}
     * unescaped; {@code sleep=<seconds>} (fractions allowed); {@code
     * exit=<code>}; {@code lines=<n>} prints {@code LINE 000001} to {@code n};
     * {@code await=<file>} waits until the file exists; {@code touch=<file>}
     * creates it; {@code child-pid=<file>} starts a child that sleeps 30 s,
     * writes its pid to the file and waits for it; {@code echo-lines} prints
     * {@code GOT[line]} for each input line, without ESC and bracketed-paste
     * markers, until end of input; {@code paste-check=<text>} reads one line
     * and prints {@code PASTED[ok]} if it is {@code text} as one bracketed
     * paste, else {@code RAW[other]}; {@code capture=<file>} copies stdin to
     * the file, byte for byte, until end of input.
     */
    public static List<String> steps(String... steps) {
        return command("steps", steps);
    }

    /** This JVM's {@code java} launcher, by absolute path. */
    public static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    /**
     * The directory (or jar) this class was loaded from, found through its own
     * class-file resource: the IntelliJ platform test class loader leaves the
     * protection domain without a code source.
     */
    private static String classesDirectory() {
        String resource = FakeProgram.class.getName().replace('.', '/') + ".class";
        URL url = FakeProgram.class.getResource("/" + resource);
        try {
            if ("jar".equals(url.getProtocol())) {
                String path = url.getPath();
                return Path.of(new URI(path.substring(0, path.indexOf("!/")))).toString();
            }
            Path directory = Path.of(url.toURI());
            for (int i = 0; i < resource.split("/").length; i++) {
                directory = directory.getParent();
            }
            return directory.toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void main(String[] argv) throws IOException, InterruptedException {
        OutputStream out = System.out;
        switch (argv[0]) {
            case "cat" -> {
                InputStream in = System.in;
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    out.write(buffer, 0, n);
                    out.flush();
                }
            }
            case "sleep" -> Thread.sleep(Long.parseLong(argv[1]) * 1000);
            case "pwd" -> print(Path.of("").toAbsolutePath().toString());
            case "args" -> {
                for (int i = 1; i < argv.length; i++) {
                    print(argv[i] + "\n");
                }
            }
            case "print" -> print(argv[1]);
            case "env" -> {
                String value = System.getenv(argv[1]);
                print(value == null ? "" : value);
            }
            case "repeat" -> print(argv[2].repeat(Integer.parseInt(argv[1])));
            case "streams" -> {
                print(argv[1]);
                System.err.print(argv[2]);
                System.err.flush();
                System.exit(Integer.parseInt(argv[3]));
            }
            case "steps" -> {
                for (int i = 1; i < argv.length; i++) {
                    step(argv[i]);
                }
            }
            default -> throw new IllegalArgumentException("unknown mode " + argv[0]);
        }
    }

    private static void step(String step) throws IOException, InterruptedException {
        int eq = step.indexOf('=');
        String name = eq < 0 ? step : step.substring(0, eq);
        String value = eq < 0 ? "" : step.substring(eq + 1);
        switch (name) {
            case "print" -> print(unescape(value));
            case "sleep" -> Thread.sleep(Math.round(Double.parseDouble(value) * 1000));
            case "exit" -> {
                System.out.flush();
                System.exit(Integer.parseInt(value));
            }
            case "lines" -> {
                StringBuilder lines = new StringBuilder();
                for (int i = 1; i <= Integer.parseInt(value); i++) {
                    lines.append(String.format("LINE %06d", i)).append('\n');
                }
                print(lines.toString());
            }
            case "await" -> {
                while (!Files.exists(Path.of(value))) {
                    Thread.sleep(50);
                }
            }
            case "touch" -> Files.write(Path.of(value), new byte[0]);
            case "child-pid" -> {
                Process child = new ProcessBuilder(command("sleep", "30")).inheritIO().start();
                Files.writeString(Path.of(value), Long.toString(child.pid()));
                child.waitFor();
            }
            case "echo-lines" -> {
                BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                for (String line; (line = in.readLine()) != null; ) {
                    String bare = line.replace("\u001b", "").replace("[200~", "").replace("[201~", "");
                    print("GOT[" + bare + "]\n");
                }
            }
            case "paste-check" -> {
                BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                String line = in.readLine();
                print(("\u001b[200~" + value + "\u001b[201~").equals(line) ? "PASTED[ok]\n" : "RAW[other]\n");
            }
            case "capture" -> {
                try (OutputStream file = Files.newOutputStream(Path.of(value))) {
                    byte[] buffer = new byte[8192];
                    for (int n; (n = System.in.read(buffer)) >= 0; ) {
                        file.write(buffer, 0, n);
                        file.flush();
                    }
                }
            }
            default -> throw new IllegalArgumentException("unknown step " + step);
        }
    }

    private static String unescape(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\\' || i + 1 == text.length()) {
                out.append(c);
                continue;
            }
            char next = text.charAt(++i);
            out.append(switch (next) {
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 'e' -> '\u001b';
                default -> next;
            });
        }
        return out.toString();
    }

    private static void print(String text) throws IOException {
        System.out.write(text.getBytes(StandardCharsets.UTF_8));
        System.out.flush();
    }
}
