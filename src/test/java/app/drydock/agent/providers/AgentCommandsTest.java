package app.drydock.agent.providers;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentCommandsTest {

    @Test
    void shellQuoteEscapesEmbeddedSingleQuotes() {
        assertEquals("'a'\\''b'", AgentCommands.shellQuote("a'b"));
    }

    @Test
    void envPrefixBuildsUnsetFlagsWithTrailingSpace() {
        assertEquals("env -u A -u B ", AgentCommands.envPrefix(List.of("A", "B")));
    }

    @Test
    void envPrefixOfEmptyListIsEmptyString() {
        assertEquals("", AgentCommands.envPrefix(List.of()));
    }

    @Test
    void envPrefixReadsAnAssignedValueFromItsFileRatherThanInliningIt() {
        Path tok = Path.of("/s/tok");
        assertEquals("env -u A TOKEN=\"$(cat '" + tok + "')\" ",
                AgentCommands.envPrefixFromFiles(List.of("A"), Map.of("TOKEN", tok)));
    }

    @Test
    void envPrefixWithAssignmentsOnlyStillEmitsEnv() {
        Path tok = Path.of("/s/tok");
        assertEquals("env TOKEN=\"$(cat '" + tok + "')\" ",
                AgentCommands.envPrefixFromFiles(List.of(), Map.of("TOKEN", tok)));
    }

    @Test
    void envPrefixOfBothEmptyIsEmptyString() {
        assertEquals("", AgentCommands.envPrefixFromFiles(List.of(), Map.of()));
    }

    /**
     * The path is interpolated into a command the shell will evaluate, so a
     * quote in it must stay inside the substitution rather than closing it.
     */
    @Test
    void envPrefixQuotesThePathSoItCannotBecomeShellSyntax() {
        Path quoted = Path.of("/s/a'b; rm -rf x");
        String dir = quoted.getParent().toString();
        assertEquals("env TOKEN=\"$(cat '" + dir + quoted.getFileSystem().getSeparator() + "a'\\''b; rm -rf x')\" ",
                AgentCommands.envPrefixFromFiles(List.of(), Map.of("TOKEN", quoted)));
    }

    /**
     * The whole point of the file: the rendered command must be able to carry
     * a path but never a secret. There is an overload that takes a path
     * literal; there is deliberately none that takes a value, because a value
     * is where a credential would go.
     */
    @Test
    void theRenderedCommandNamesTheFileAndNeverTheSecretItHolds() {
        Path tok = Path.of("/s/tok");
        String rendered = AgentCommands.envPrefixFromFiles(List.of("A"), Map.of("TOKEN", tok));

        assertTrue(rendered.contains(tok.toString()), rendered);
        assertTrue(rendered.contains("$(cat "), rendered);
    }

    @Test
    void literalPathIsQuotedSoASpaceSurvives() {
        Path config = Path.of("/Users/x/Library/Application Support/ClaudeProjectManager/mcp/s1.json");
        String prefix = AgentCommands.envPrefix(
                List.of("PI_CODING_AGENT"), Map.of("DRYDOCK_MCP_CONFIG", config), Map.of());
        assertEquals("env -u PI_CODING_AGENT DRYDOCK_MCP_CONFIG='" + config + "' ", prefix);
    }

    @Test
    void fromFilesStillReadsTheFileAtExecTime() {
        Path token = Path.of("/state/mcp/s1.token");
        String prefix = AgentCommands.envPrefix(List.of(), Map.of(), Map.of("TOKEN", token));
        assertEquals("env TOKEN=\"$(cat '" + token + "')\" ", prefix);
    }

    @Test
    void allEmptyYieldsEmpty() {
        assertEquals("", AgentCommands.envPrefix(List.of(), Map.of(), Map.of()));
    }
}
