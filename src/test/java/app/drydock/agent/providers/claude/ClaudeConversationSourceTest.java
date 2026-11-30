package app.drydock.agent.providers.claude;

import app.drydock.agent.api.ResumeCostEstimate;
import app.drydock.agent.providers.claude.internal.ConversationCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClaudeConversationSourceTest {

    @Test
    void compactBoundaryReplacesThePreCompactionContext(@TempDir Path root) throws Exception {
        Path cwd = root.resolve("repo");
        Files.createDirectories(cwd);
        ConversationCatalog catalog = new ConversationCatalog(root.resolve("projects"));
        Path project = catalog.projectDirFor(cwd);
        Files.createDirectories(project);
        String id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        Files.writeString(project.resolve(id + ".jsonl"), """
                {"type":"assistant","message":{"model":"claude-opus-4-6","usage":{"input_tokens":10,"cache_creation_input_tokens":190000,"cache_read_input_tokens":10000}}}
                {"type":"system","subtype":"compact_boundary","compactMetadata":{"postTokens":12000}}
                """);

        ResumeCostEstimate estimate = new ClaudeConversationSource(catalog)
                .estimateResumeCost(cwd, id).orElseThrow();

        assertEquals(12_000, estimate.contextTokens());
        assertEquals(0.075, estimate.maximumInputCostUsd(), 0.000_001);
    }

    @Test
    void lastModelIsTheLastAssistantEntryInTheTailNotASidechain(@TempDir Path root) throws Exception {
        Path cwd = root.resolve("repo");
        Files.createDirectories(cwd);
        ConversationCatalog catalog = new ConversationCatalog(root.resolve("projects"));
        Path project = catalog.projectDirFor(cwd);
        Files.createDirectories(project);
        String id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        Files.writeString(project.resolve(id + ".jsonl"), """
                {"type":"assistant","message":{"model":"claude-sonnet-4-6","usage":{"input_tokens":10}}}
                {"type":"assistant","isSidechain":true,"message":{"model":"claude-haiku-latest","usage":{"input_tokens":10}}}
                {"type":"assistant","message":{"model":"claude-opus-4-6","usage":{"input_tokens":10}}}
                """);

        assertEquals(Optional.of("claude-opus-4-6"),
                new ClaudeConversationSource(catalog).lastModel(cwd, id));
    }

    @Test
    void lastModelIgnoresASidechainTailAndMissingTranscriptsAnswerEmpty(@TempDir Path root) throws Exception {
        Path cwd = root.resolve("repo");
        Files.createDirectories(cwd);
        ConversationCatalog catalog = new ConversationCatalog(root.resolve("projects"));
        Path project = catalog.projectDirFor(cwd);
        Files.createDirectories(project);
        String id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        Files.writeString(project.resolve(id + ".jsonl"), """
                {"type":"assistant","message":{"model":"claude-sonnet-4-6","usage":{"input_tokens":10}}}
                {"type":"assistant","isSidechain":true,"message":{"model":"claude-haiku-latest","usage":{"input_tokens":10}}}
                {"type":"assistant","isSidechain":true,"message":{"model":"claude-haiku-2","usage":{"input_tokens":10}}}
                """);

        assertEquals(Optional.of("claude-sonnet-4-6"),
                new ClaudeConversationSource(catalog).lastModel(cwd, id));
        assertEquals(Optional.empty(), new ClaudeConversationSource(catalog).lastModel(cwd, "no-such-id"));
    }

    @Test
    void lastModelReadsAssistantRowsWrittenWithSpacesAroundTheTypeColon(@TempDir Path root) throws Exception {
        Path cwd = root.resolve("repo");
        Files.createDirectories(cwd);
        ConversationCatalog catalog = new ConversationCatalog(root.resolve("projects"));
        Path project = catalog.projectDirFor(cwd);
        Files.createDirectories(project);
        String id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        Files.writeString(project.resolve(id + ".jsonl"), """
                {"type":"assistant","message":{"model":"claude-sonnet-4-6","usage":{"input_tokens":10}}}
                {"type": "assistant", "message": {"model": "claude-opus-4-6", "usage": {"input_tokens": 10}}}
                """);

        assertEquals(Optional.of("claude-opus-4-6"),
                new ClaudeConversationSource(catalog).lastModel(cwd, id),
                "a pretty-printed row is still an assistant row: the badge must not fall back to an older model");
    }
}
