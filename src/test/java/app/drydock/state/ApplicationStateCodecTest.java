package app.drydock.state;

import app.drydock.domain.SessionWorkspace;
import app.drydock.domain.PrLink;
import app.drydock.domain.AgentBinding;
import app.drydock.agent.api.AgentKind;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.HandoffBrief;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.ModelTiers;
import app.drydock.domain.PrState;
import app.drydock.domain.Repository;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.RepositorySettings;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SshRemote;
import app.drydock.domain.UiTheme;
import app.drydock.domain.Workflow;
import app.drydock.domain.WorkflowBrief;
import app.drydock.domain.WorkflowId;
import app.drydock.domain.WorkflowStatus;
import app.drydock.domain.WorkspaceBoxBinding;
import app.drydock.domain.WorkspaceUiState;
import app.drydock.review.SessionReviewScopes;
import app.drydock.state.json.JsonParser;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonWriter;
import app.drydock.state.json.JsonValue.JsonArray;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;
import app.drydock.testing.Hosts;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cosmetic UI fields must decode leniently: a malformed {@code
 * selectedRepositoryId} or {@code expandedRepositoryIds} entry must never
 * make the whole state file look corrupt (which would back it up and drop
 * every repository and session).
 */
class ApplicationStateCodecTest {

    private static final String REPO_ID = "11111111-2222-3333-4444-555555555555";
    private static final String SESSION_ID = "22222222-3333-4444-5555-666666666666";
    private static final String OTHER_ID = "99999999-8888-7777-6666-555555555555";

    private static final String SESSION_WITHOUT_PROVENANCE = Hosts.hostJson("""
            {
              "schemaVersion": 2,
              "repositories": [
                {
                  "id": "%s",
                  "root": "/tmp/repo",
                  "displayName": "repo",
                  "addedAt": "2026-01-01T00:00:00Z",
                  "lastOpenedAt": "2026-01-02T00:00:00Z",
                  "settings": {}
                }
              ],
              "sessions": [
                {
                  "id": "22222222-3333-4444-5555-666666666666",
                  "repositoryId": "%s",
                  "displayName": "s",
                  "workingDirectory": "/tmp/repo",
                  "status": "INACTIVE",
                  "createdAt": "2026-01-01T00:00:00Z",
                  "lastOpenedAt": "2026-01-02T00:00:00Z"
                }
              ],
              "ui": {"selectedRepositoryId": null, "sidebarWidth": 260.0, "expandedRepositoryIds": []}
            }
            """.formatted(REPO_ID, REPO_ID));

    private static String document(String uiJson) {
        return Hosts.hostJson("""
                {
                  "schemaVersion": 2,
                  "repositories": [
                    {
                      "id": "%s",
                      "root": "/tmp/repo",
                      "displayName": "repo",
                      "addedAt": "2026-01-01T00:00:00Z",
                      "lastOpenedAt": "2026-01-02T00:00:00Z",
                      "settings": {}
                    }
                  ],
                  "sessions": [],
                  "ui": %s
                }
                """.formatted(REPO_ID, uiJson));
    }

    @Test
    void sessionWithoutBranchCreatedHereDecodesToTrue() {
        // Every session persisted before this field existed did create its
        // own branch; defaulting to false would silently stop deleting
        // branches Drydock is responsible for.
        ApplicationState state = ApplicationStateCodec.fromJson(JsonParser.parse(SESSION_WITHOUT_PROVENANCE));

        assertTrue(state.sessions().get(0).branchCreatedHere());
    }

    @Test
    void malformedSelectedRepositoryIdDecodesToNoSelection() {
        ApplicationState state = ApplicationStateCodec.fromJson(JsonParser.parse(document(
                "{\"selectedRepositoryId\": \"not-a-uuid\", \"sidebarWidth\": 260.0, \"expandedRepositoryIds\": []}")));

        assertEquals(1, state.repositories().size());
        assertTrue(state.ui().selectedRepositoryId().isEmpty());
    }

    @Test
    void malformedExpandedRepositoryIdEntryIsSkippedOthersKept() {
        ApplicationState state = ApplicationStateCodec.fromJson(JsonParser.parse(document(
                "{\"selectedRepositoryId\": null, \"sidebarWidth\": 260.0,"
                        + " \"expandedRepositoryIds\": [\"not-a-uuid\", \"" + OTHER_ID + "\"]}")));

        assertEquals(1, state.repositories().size());
        assertEquals(1, state.ui().expandedRepositoryIds().size());
        assertTrue(state.ui().expandedRepositoryIds().contains(RepositoryId.of(OTHER_ID)));
    }

    @Test
    void wellFormedUiStillDecodes() {
        ApplicationState state = ApplicationStateCodec.fromJson(JsonParser.parse(document(
                "{\"selectedRepositoryId\": \"" + REPO_ID + "\", \"sidebarWidth\": 300.0,"
                        + " \"expandedRepositoryIds\": [\"" + REPO_ID + "\"]}")));

        assertEquals(RepositoryId.of(REPO_ID), state.ui().selectedRepositoryId().orElseThrow());
        assertEquals(300.0, state.ui().sidebarWidth());
        assertTrue(state.ui().expandedRepositoryIds().contains(RepositoryId.of(REPO_ID)));
    }

    @Test
    void remoteRepositoryRoundTrips() {
        SshRemote remote = new SshRemote("user@h", "/srv/app");
        Repository repo = new Repository(RepositoryId.newId(), remote.placeholderRoot(), "app",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT, remote);
        ApplicationState state = new ApplicationState(List.of(repo), List.of(), List.of(), WorkspaceUiState.empty(), List.of());

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        Repository decodedRepo = decoded.repositories().getFirst();
        assertTrue(decodedRepo.isRemote());
        assertEquals(remote, decodedRepo.remote());
        assertEquals(remote.placeholderRoot(), decodedRepo.root());
    }

    @Test
    void repositoryWithoutRemoteMemberDecodesAsLocal() {
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/x").toAbsolutePath(), "x",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        ApplicationState state = new ApplicationState(List.of(repo), List.of(), List.of(), WorkspaceUiState.empty(), List.of());
        JsonValue json = ApplicationStateCodec.toJson(state);

        // A local repo writes no "remote" member at all (older builds must
        // not trip over it, and absent-vs-null must be indistinguishable).
        JsonObject repoObj = (JsonObject) ((JsonArray) ((JsonObject) json).get("repositories")).elements().getFirst();
        assertFalse(repoObj.has("remote"));

        assertFalse(ApplicationStateCodec.fromJson(json).repositories().getFirst().isRemote());
    }

    @Test
    void malformedRemoteMemberDecodesAsLocalNotCorrupt() {
        // Lenient like prState/theme: a bad "remote" must never cost the
        // user their whole state file.
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/x").toAbsolutePath(), "x",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        ApplicationState state = new ApplicationState(List.of(repo), List.of(), List.of(), WorkspaceUiState.empty(), List.of());
        JsonObject json = (JsonObject) ApplicationStateCodec.toJson(state);
        JsonObject repoObj = (JsonObject) ((JsonArray) json.get("repositories")).elements().getFirst();
        JsonObject badRemote = JsonObject.empty();
        badRemote.put("host", new JsonString("-starts-with-dash"));
        badRemote.put("path", new JsonString("/x"));
        repoObj.put("remote", badRemote);

        assertFalse(ApplicationStateCodec.fromJson(json).repositories().getFirst().isRemote());
    }

    @Test
    void missingAgentKindDecodesAsClaude() {
        // Build a session JSON WITHOUT agentKind (pre-migration shape) and decode it.
        String json = Hosts.hostJson("""
                {"schemaVersion":2,"repositories":[],"sessions":[
                  {"id":"22222222-3333-4444-5555-666666666666","repositoryId":"%s","displayName":"Session 1",
                   "claudeSessionId":"abc","workingDirectory":"/tmp",
                   "status":"INACTIVE","createdAt":"2020-01-01T00:00:00Z","lastOpenedAt":"2020-01-01T00:00:00Z",
                   "prState":"NONE","branchCreatedHere":true}]}""".formatted(REPO_ID));
        ApplicationState state = ApplicationStateCodec.fromJson(JsonParser.parse(json));
        ManagedAgentSession session = state.sessions().get(0);
        assertEquals(AgentKind.CLAUDE, session.agentKind());
        assertEquals(Optional.of("abc"), session.agentSessionId()); // legacy field name still read
    }

    @Test
    void unknownAgentKindIsRetainedAsUnsupported() {
        String json = Hosts.hostJson("""
                {"schemaVersion":2,"repositories":[],"sessions":[
                  {"id":"22222222-3333-4444-5555-666666666666","repositoryId":"%s","agentKind":"gemini","displayName":"Session 1",
                   "workingDirectory":"/tmp","status":"INACTIVE",
                   "createdAt":"2020-01-01T00:00:00Z","lastOpenedAt":"2020-01-01T00:00:00Z",
                   "prState":"NONE","branchCreatedHere":true}]}""".formatted(REPO_ID));
        ApplicationState state = ApplicationStateCodec.fromJson(JsonParser.parse(json));
        ManagedAgentSession session = state.sessions().get(0);
        assertEquals(SessionStatus.UNSUPPORTED_AGENT, session.status());
        assertEquals(AgentKind.CLAUDE, session.agentKind()); // placeholder kind; status marks it unusable
    }

    @Test
    void agentKindRoundTrips() {
        ManagedAgentSession session = new ManagedAgentSession(
                ManagedSessionId.newId(), RepositoryId.of(REPO_ID), "Session 1",
                new AgentBinding(AgentKind.CODEX, Optional.of("id"), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp").toAbsolutePath(), Optional.empty(), true),
                SessionStatus.RUNNING, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty());
        ApplicationState state = ApplicationState.empty().withSessions(List.of(session));
        ApplicationState roundTripped = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));
        assertEquals(AgentKind.CODEX, roundTripped.sessions().get(0).agentKind());
        assertEquals(Optional.of("id"), roundTripped.sessions().get(0).agentSessionId());
    }

    @Test
    void sessionWithBranchCreatedHereFalseRoundTrips() {
        // Regression guard: if encode/decode flips or drops an explicit
        // false on branchCreatedHere, the whole suite must break.
        // A false value protects a pre-existing branch from deletion.
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        ManagedAgentSession session = new ManagedAgentSession(
                ManagedSessionId.newId(), repo.id(), "test session",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp/repo/wd").toAbsolutePath(), Optional.empty(), false),
                SessionStatus.INACTIVE, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty());
        ApplicationState state = new ApplicationState(List.of(repo), List.of(session), List.of(), WorkspaceUiState.empty(), List.of());

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertFalse(decoded.sessions().getFirst().branchCreatedHere());
    }

    @Test
    void namePinnedSurvivesARoundTrip() {
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        ManagedAgentSession pinned = new ManagedAgentSession(
                ManagedSessionId.newId(), repo.id(), "test session",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp/repo/wd").toAbsolutePath(), Optional.empty(), true),
                SessionStatus.INACTIVE, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), true, Optional.empty());
        ApplicationState state = new ApplicationState(List.of(repo), List.of(pinned), List.of(), WorkspaceUiState.empty(), List.of());

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertTrue(decoded.sessions().getFirst().namePinned());
    }

    @Test
    void aSessionWrittenBeforeThisMemberDecodesUnpinned() {
        // VALID_SESSION has no "namePinned" member at all, as every state
        // file written before this change.
        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(VALID_SESSION)));

        assertFalse(decoded.sessions().getFirst().namePinned());
    }

    @Test
    void aMalformedNamePinnedDecodesUnpinned() {
        // Unlike branchCreatedHere, which decodes TRUE when absent or
        // malformed by deliberate choice, an unreadable pin means "nobody
        // has claimed this name" -- the safe reading, since the pin only
        // ever removes ability.
        String session = VALID_SESSION.replace(
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\"",
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\",\n  \"namePinned\": \"yes\"");

        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session)));

        assertFalse(decoded.sessions().getFirst().namePinned());
    }

    @Test
    void evalModeRoundTrips() {
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        ManagedAgentSession eval = new ManagedAgentSession(
                ManagedSessionId.newId(), repo.id(), "eval session",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp/repo/wd").toAbsolutePath(), Optional.empty(), true),
                SessionStatus.INACTIVE, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty(), true);
        ApplicationState state = new ApplicationState(List.of(repo), List.of(eval), List.of(), WorkspaceUiState.empty(), List.of());

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertTrue(decoded.sessions().getFirst().evalMode());
    }

    @Test
    void aSessionWrittenBeforeEvalModeDecodesAsNonEval() {
        // VALID_SESSION has no "evalMode" member, as every state file
        // written before this change.
        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(VALID_SESSION)));

        assertFalse(decoded.sessions().getFirst().evalMode());
    }

    @Test
    void aMalformedEvalModeDecodesAsNonEval() {
        String session = VALID_SESSION.replace(
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\"",
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\",\n\"evalMode\": \"not-a-boolean\"");
        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session)));

        assertFalse(decoded.sessions().getFirst().evalMode());
    }

    @Test
    void readOnlyModeRoundTrips() {
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        ManagedAgentSession readOnly = new ManagedAgentSession(
                ManagedSessionId.newId(), repo.id(), "reading session",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty(), SessionMode.READ_ONLY),
                new SessionWorkspace(Path.of("/tmp/repo/wd").toAbsolutePath(), Optional.empty(), true),
                SessionStatus.INACTIVE, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty());
        ApplicationState state = new ApplicationState(List.of(repo), List.of(readOnly), List.of(),
                WorkspaceUiState.empty(), List.of());

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertEquals(SessionMode.READ_ONLY, decoded.sessions().getFirst().mode());
        assertTrue(decoded.sessions().getFirst().readOnly());
    }

    @Test
    void aSessionWrittenBeforeModeDecodesAsWriting() {
        // VALID_SESSION has no "mode" member, as every state file written
        // before read-only sessions existed. Defaulting the other way would
        // silently strip edit rights from a session whose owner believes it
        // still has them.
        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(VALID_SESSION)));

        assertEquals(SessionMode.WRITES, decoded.sessions().getFirst().mode());
    }

    @Test
    void anUnrecognizedModeDecodesAsWriting() {
        String session = VALID_SESSION.replace(
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\"",
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\",\n\"mode\": \"SOMETHING_ELSE\"");

        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session)));

        assertEquals(SessionMode.WRITES, decoded.sessions().getFirst().mode());
    }

    @Test
    void repositoryLastUsedAgentRoundTrips() {
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT)
                .withSettings(RepositorySettings.DEFAULT.withLastUsedAgent(AgentKind.CODEX));
        ApplicationState state = ApplicationState.empty().withRepositories(List.of(repo));

        ApplicationState back = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertEquals(Optional.of(AgentKind.CODEX), back.repositories().get(0).settings().lastUsedAgent());
    }

    @Test
    void repositoryWithoutLastUsedAgentDecodesEmpty() {
        // A repo whose settings object is empty (pre-migration) → empty lastUsedAgent.
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        ApplicationState state = ApplicationState.empty().withRepositories(List.of(repo));

        ApplicationState back = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertTrue(back.repositories().get(0).settings().lastUsedAgent().isEmpty());
    }

    @Test
    void repositoryLastUsedModelsRoundTrip() {
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT)
                .withSettings(RepositorySettings.DEFAULT
                        .withLastUsedModel(AgentKind.PI, Optional.of("ai-gw-bedrock/bedrock/openai.gpt-5.4"))
                        .withLastUsedModel(AgentKind.CLAUDE, Optional.of("sonnet")));
        ApplicationState state = ApplicationState.empty().withRepositories(List.of(repo));

        ApplicationState back = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertEquals(Optional.of("ai-gw-bedrock/bedrock/openai.gpt-5.4"),
                back.repositories().get(0).settings().lastUsedModel(AgentKind.PI));
        assertEquals(Optional.of("sonnet"),
                back.repositories().get(0).settings().lastUsedModel(AgentKind.CLAUDE));
    }

    @Test
    void unknownAgentNamesAndNonStringModelsAreSkippedLeniently() {
        // Lenient per-entry, like the cosmetic-UI rules demand: one bad entry
        // must not cost the whole repository — the good entries survive.
        String json = Hosts.hostJson("""
                {"schemaVersion": 2, "repositories": [{
                    "id": "%s", "root": "/tmp/repo", "displayName": "repo",
                    "addedAt": "2026-01-01T00:00:00Z", "lastOpenedAt": "2026-01-01T00:00:00Z",
                    "settings": {"lastUsedModels": {
                        "not-a-kind": "sonnet",
                        "pi": 42,
                        "claude": "sonnet"
                    }}
                }], "sessions": [], "ui": {}}
                """.formatted(RepositoryId.newId().value()));

        ApplicationState back = ApplicationStateCodec.fromJson(JsonParser.parse(json));

        assertEquals(Optional.of("sonnet"),
                back.repositories().getFirst().settings().lastUsedModel(AgentKind.CLAUDE));
        assertTrue(back.repositories().getFirst().settings().lastUsedModel(AgentKind.PI).isEmpty());
    }

    @Test
    void repositoryLastUsedTiersRoundTrip() {
        ModelTiers tiers = new ModelTiers(Optional.of("opus"), Optional.of("sonnet"), Optional.of("haiku"));
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT)
                .withSettings(RepositorySettings.DEFAULT.withLastUsedTiers(AgentKind.CLAUDE, tiers));
        ApplicationState state = ApplicationState.empty().withRepositories(List.of(repo));

        ApplicationState back = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertEquals(Optional.of(tiers), back.repositories().get(0).settings().lastUsedTiers(AgentKind.CLAUDE));
    }

    @Test
    void aPartiallyFilledTierRoundTripsWithItsEmptyMembers() {
        ModelTiers tiers = new ModelTiers(Optional.of("opus"), Optional.empty(), Optional.empty());
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT)
                .withSettings(RepositorySettings.DEFAULT.withLastUsedTiers(AgentKind.PI, tiers));
        ApplicationState state = ApplicationState.empty().withRepositories(List.of(repo));

        ApplicationState back = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertEquals(Optional.of(tiers), back.repositories().get(0).settings().lastUsedTiers(AgentKind.PI));
    }

    @Test
    void malformedTierEntriesAndMembersAreSkippedLeniently() {
        // Per-entry and per-field leniency, same as lastUsedModels: an unknown
        // agent, a non-object tier value and a non-string member are each
        // skipped; the well-formed entries survive.
        String json = Hosts.hostJson("""
                {"schemaVersion": 2, "repositories": [{
                    "id": "%s", "root": "/tmp/repo", "displayName": "repo",
                    "addedAt": "2026-01-01T00:00:00Z", "lastOpenedAt": "2026-01-01T00:00:00Z",
                    "settings": {"lastUsedTiers": {
                        "not-a-kind": {"strong": "opus"},
                        "pi": "not-an-object",
                        "claude": {"strong": "opus", "mid": 42, "low": "haiku"}
                    }}
                }], "sessions": [], "ui": {}}
                """.formatted(RepositoryId.newId().value()));

        ApplicationState back = ApplicationStateCodec.fromJson(JsonParser.parse(json));

        assertEquals(Optional.of(new ModelTiers(Optional.of("opus"), Optional.empty(), Optional.of("haiku"))),
                back.repositories().getFirst().settings().lastUsedTiers(AgentKind.CLAUDE));
        assertTrue(back.repositories().getFirst().settings().lastUsedTiers(AgentKind.PI).isEmpty());
    }

    /**
     * A well-formed session document, as a template for the strict-decode
     * regression tests below: each replaces exactly one field of {@link
     * #VALID_SESSION} with something malformed, pinning that field as a
     * genuinely-strict field of {@code sessionFromJson} (as opposed to the
     * lenient fields exercised elsewhere in this file).
     */
    private static String sessionDocument(String sessionJson) {
        return Hosts.hostJson("""
                {
                  "schemaVersion": 2,
                  "repositories": [
                    {
                      "id": "%s",
                      "root": "/tmp/repo",
                      "displayName": "repo",
                      "addedAt": "2026-01-01T00:00:00Z",
                      "lastOpenedAt": "2026-01-02T00:00:00Z",
                      "settings": {}
                    }
                  ],
                  "sessions": [%s],
                  "ui": {"selectedRepositoryId": null, "sidebarWidth": 260.0, "expandedRepositoryIds": []}
                }
                """.formatted(REPO_ID, sessionJson));
    }

    private static final String VALID_SESSION = Hosts.hostJson("""
            {
              "id": "22222222-3333-4444-5555-666666666666",
              "repositoryId": "%s",
              "displayName": "s",
              "workingDirectory": "/tmp/repo",
              "status": "INACTIVE",
              "createdAt": "2026-01-01T00:00:00Z",
              "lastOpenedAt": "2026-01-02T00:00:00Z"
            }
            """.formatted(REPO_ID));

    @Test
    void sessionMissingIdThrowsStateDecodeException() {
        // requireString(obj, "id") throws when the field is absent.
        String session = VALID_SESSION.replace(
                "\"id\": \"22222222-3333-4444-5555-666666666666\",\n", "");

        assertThrows(StateDecodeException.class,
                () -> ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session))));
    }

    @Test
    void sessionMissingRepositoryIdThrowsStateDecodeException() {
        // requireString(obj, "repositoryId") throws when the field is absent.
        String session = VALID_SESSION.replace(
                "\"repositoryId\": \"" + REPO_ID + "\",\n", "");

        assertThrows(StateDecodeException.class,
                () -> ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session))));
    }

    @Test
    void sessionWithUnparseableCreatedAtThrowsStateDecodeException() {
        // Instant.parse(requireString(obj, "createdAt")) throws DateTimeException,
        // caught and rethrown as StateDecodeException.
        String session = VALID_SESSION.replace(
                "\"createdAt\": \"2026-01-01T00:00:00Z\"", "\"createdAt\": \"not-an-instant\"");

        assertThrows(StateDecodeException.class,
                () -> ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session))));
    }

    @Test
    void sessionWithInvalidStatusThrowsStateDecodeException() {
        // statusFromPersisted(requireString(obj, "status")) throws
        // StateDecodeException for a wire value it does not recognize.
        String session = VALID_SESSION.replace(
                "\"status\": \"INACTIVE\"", "\"status\": \"NOT_A_REAL_STATUS\"");

        assertThrows(StateDecodeException.class,
                () -> ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session))));
    }

    // ---- status migration: execution sessions, plan T1 ---------------------

    private static String sessionWithStatus(String status) {
        return Hosts.hostJson("""
                {"id":"%s","repositoryId":"%s","displayName":"migrating session",
                 "agentKind":"claude","agentSessionId":"conv-1",
                 "agentSessionName":"the conversation","workingDirectory":"/tmp/repo/wd","worktreeRoot":null,
                 "status":"%s","createdAt":"2026-01-01T00:00:00Z","lastOpenedAt":"2026-01-02T00:00:00Z",
                 "lastExitCode":null,"prState":"NONE","prNumber":null,
                 "branchCreatedHere":true,"namePinned":false,"forkedFrom":null,"evalMode":false}
                """.formatted(SESSION_ID, REPO_ID, status));
    }

    private static String documentWithSessions(String... sessionJsons) {
        return """
                {"schemaVersion":2,"repositories":[],"sessions":[%s],"ui":{}}
                """.formatted(String.join(",", sessionJsons));
    }

    @Test
    void legacyInactiveAndExitedRowsMigrateToIdleWithoutLosingTheRow() {
        // AC6: existing v1/v2 EXITED/INACTIVE rows migrate to IDLE without
        // losing agent ids or workspaces. No row may be dropped.
        ApplicationState state = ApplicationStateCodec.fromJson(JsonParser.parse(documentWithSessions(
                sessionWithStatus("INACTIVE"), sessionWithStatus("EXITED"))));

        assertEquals(2, state.sessions().size(), "the migration must not drop legacy rows");
        for (ManagedAgentSession session : state.sessions()) {
            assertEquals(SessionStatus.IDLE, session.status());
            assertEquals(Optional.of("conv-1"), session.agentSessionId());
            assertEquals(Path.of("/tmp/repo/wd").toAbsolutePath(), session.workingDirectory());
        }
    }

    @Test
    void coldTransientStartingRunningAndStoppingNormalizeToIdle() {
        // STARTING/RUNNING/STOPPING are execution projections; a persisted
        // one survived a restart, so no execution can still be live. The row
        // stays, normalized to the durable no-process state.
        ApplicationState state = ApplicationStateCodec.fromJson(JsonParser.parse(documentWithSessions(
                sessionWithStatus("STARTING"), sessionWithStatus("RUNNING"), sessionWithStatus("STOPPING"))));

        assertEquals(3, state.sessions().size(), "a transient persisted status must never drop a row");
        for (ManagedAgentSession session : state.sessions()) {
            assertEquals(SessionStatus.IDLE, session.status());
        }
    }

    @Test
    void idleRoundTripsThroughTheCodec() {
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        ManagedAgentSession idle = new ManagedAgentSession(
                ManagedSessionId.newId(), repo.id(), "idle session",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp/repo/wd").toAbsolutePath(), Optional.empty(), true),
                SessionStatus.IDLE, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty());
        ApplicationState state = new ApplicationState(List.of(repo), List.of(idle), List.of(),
                WorkspaceUiState.empty(), List.of());

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertEquals(SessionStatus.IDLE, decoded.sessions().getFirst().status());
    }

    @Test
    void statusFromPersistedMapsEveryLegacyAndTransientWireValueToIdle() {
        // The explicit seam, pinned directly: every old wire value stays
        // readable, and the durable result of each is IDLE.
        for (String wire : new String[] {"IDLE", "INACTIVE", "EXITED", "STARTING", "RUNNING", "STOPPING"}) {
            assertEquals(SessionStatus.IDLE, ApplicationStateCodec.statusFromPersisted(wire), wire);
        }
    }

    @Test
    void durableErrorStatusesDecodeAsThemselvesThroughTheSeam() {
        // FAILED, MISSING_WORKING_DIRECTORY and UNSUPPORTED_AGENT stay
        // visible error states — a failure keeps its identity.
        assertEquals(SessionStatus.FAILED, ApplicationStateCodec.statusFromPersisted("FAILED"));
        assertEquals(SessionStatus.MISSING_WORKING_DIRECTORY,
                ApplicationStateCodec.statusFromPersisted("MISSING_WORKING_DIRECTORY"));
        assertEquals(SessionStatus.UNSUPPORTED_AGENT,
                ApplicationStateCodec.statusFromPersisted("UNSUPPORTED_AGENT"));
    }

    @Test
    void unrecognizedStatusStillFailsTheDecode() {
        // Status is strict decode, unlike the cosmetic UI fields: an
        // unrecognized value fails the session entry rather than migrating
        // to a guess.
        assertThrows(StateDecodeException.class,
                () -> ApplicationStateCodec.statusFromPersisted("PAUSED"));
    }

    @Test
    void fontSizesRoundTrip() {
        ApplicationState state = new ApplicationState(List.of(), List.of(), List.of(),
                WorkspaceUiState.empty().withUiFontSize(15).withTerminalFontSize(11), List.of());

        ApplicationState decoded = ApplicationStateCodec.fromJson(
                JsonParser.parse(JsonWriter.write(ApplicationStateCodec.toJson(state))));

        assertEquals(15, decoded.ui().uiFontSize());
        assertEquals(11, decoded.ui().terminalFontSize());
    }

    @Test
    void absentFontSizesDecodeToTheDefaults() {
        // A state file written before this feature existed: the ui object
        // has no font-size members at all.
        JsonValue json = JsonParser.parse("""
                {"schemaVersion":%d,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK"}}
                """.formatted(ApplicationStateCodec.SCHEMA_VERSION));

        WorkspaceUiState ui = ApplicationStateCodec.fromJson(json).ui();

        assertEquals(13.0, ui.uiFontSize());
        assertEquals(13.0, ui.terminalFontSize());
    }

    @Test
    void malformedFontSizesDecodeToTheDefaultsWithoutFailingTheWholeState() {
        JsonValue json = JsonParser.parse("""
                {"schemaVersion":%d,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK",
                       "uiFontSize":"enormous","terminalFontSize":null}}
                """.formatted(ApplicationStateCodec.SCHEMA_VERSION));

        WorkspaceUiState ui = ApplicationStateCodec.fromJson(json).ui();

        assertEquals(13.0, ui.uiFontSize());
        assertEquals(13.0, ui.terminalFontSize());
    }

    @Test
    void outOfRangeFontSizeSurvivesTheDecodeUnchanged() {
        // The codec does not clamp -- range ownership belongs to the point
        // of application (ThemeManager / TerminalThemes), exactly like
        // sidebarWidth, which the SplitPane clamps at use. A hand-edited
        // value is honoured as far as it can be, never silently rewritten.
        JsonValue json = JsonParser.parse("""
                {"schemaVersion":%d,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK",
                       "uiFontSize":900.0,"terminalFontSize":0.0}}
                """.formatted(ApplicationStateCodec.SCHEMA_VERSION));

        WorkspaceUiState ui = ApplicationStateCodec.fromJson(json).ui();

        assertEquals(900.0, ui.uiFontSize());
        assertEquals(0.0, ui.terminalFontSize());
    }
    // ---- handoff briefs and fork lineage -----------------------------------

    private static ManagedAgentSession plainSession() {
        return new ManagedAgentSession(
                ManagedSessionId.newId(), RepositoryId.of(REPO_ID), "Session 1",
                new AgentBinding(AgentKind.CLAUDE, Optional.empty(), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp").toAbsolutePath(), Optional.empty(), true),
                SessionStatus.RUNNING, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty());
    }

    private static HandoffBrief fullBrief(ManagedSessionId sessionId) {
        return new HandoffBrief(
                sessionId, "Ship the fork gesture", "Wire the banner",
                Optional.of("Fork, never switch in place"),
                Optional.of("Chose briefing over transcript translation"),
                Optional.of("Rejected an API proxy: it buys nothing at this fidelity bar"),
                Optional.of("Human said stop rewriting the parser"),
                Instant.parse("2026-08-12T10:15:30Z"),
                Optional.of("abc1234"),
                HandoffBrief.Author.AGENT);
    }

    @Test
    void handoffBriefRoundTrips() {
        HandoffBrief brief = fullBrief(ManagedSessionId.newId());
        ApplicationState state = ApplicationState.empty().withHandoffBriefs(List.of(brief));

        assertEquals(List.of(brief),
                ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state)).handoffBriefs());
    }

    @Test
    void absentOptionalSlotsRoundTripAsAbsentRatherThanBlank() {
        HandoffBrief minimal = new HandoffBrief(
                ManagedSessionId.newId(), "Goal", "Next",
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Instant.parse("2026-08-12T10:15:30Z"), Optional.empty(), HandoffBrief.Author.HUMAN);

        HandoffBrief decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(
                ApplicationState.empty().withHandoffBriefs(List.of(minimal)))).handoffBriefs().get(0);

        assertEquals(Optional.empty(), decoded.approach());
        assertEquals(Optional.empty(), decoded.writtenAtCommit());
        assertEquals(HandoffBrief.Author.HUMAN, decoded.author());
    }

    @Test
    void stateWrittenBeforeHandoffBriefsExistedDecodesToNone() {
        String legacy = """
                {"schemaVersion":2,"repositories":[],"sessions":[],"ui":{}}""";

        assertEquals(List.of(),
                ApplicationStateCodec.fromJson(JsonParser.parse(legacy)).handoffBriefs());
    }

    @Test
    void anAuthorlessBriefDecodesAsAgentWritten() {
        // Every brief written before the member existed came from session_handoff.
        String noAuthor = """
                {"schemaVersion":2,"repositories":[],"sessions":[],"ui":{},
                 "handoffBriefs":[{"sessionId":"%s","goal":"g","nextStep":"n",
                                   "writtenAt":"2026-08-12T10:15:30Z"}]}""".formatted(REPO_ID);

        assertEquals(HandoffBrief.Author.AGENT,
                ApplicationStateCodec.fromJson(JsonParser.parse(noAuthor)).handoffBriefs().get(0).author());
    }

    @Test
    void aMalformedBriefIsDroppedWithoutCostingTheGoodOnes() {
        // Unlike a malformed session, which still fails the decode: a session
        // is the user's work, a brief is only a note about it.
        String mixed = """
                {"schemaVersion":2,"repositories":[],"sessions":[],"ui":{},
                 "handoffBriefs":[{"sessionId":"not-a-uuid","goal":"g","nextStep":"n",
                                   "writtenAt":"2026-08-12T10:15:30Z"},
                                  {"sessionId":"%s","goal":"kept","nextStep":"n",
                                   "writtenAt":"2026-08-12T10:15:30Z"}]}""".formatted(REPO_ID);

        List<HandoffBrief> briefs = ApplicationStateCodec.fromJson(JsonParser.parse(mixed)).handoffBriefs();

        assertEquals(1, briefs.size());
        assertEquals("kept", briefs.get(0).goal());
    }

    @Test
    void aBriefMissingARequiredSlotIsDroppedNotThrown() {
        String noGoal = """
                {"schemaVersion":2,"repositories":[],"sessions":[],"ui":{},
                 "handoffBriefs":[{"sessionId":"%s","nextStep":"n",
                                   "writtenAt":"2026-08-12T10:15:30Z"}]}""".formatted(REPO_ID);

        assertEquals(List.of(), ApplicationStateCodec.fromJson(JsonParser.parse(noGoal)).handoffBriefs());
    }

    @Test
    void forkedFromRoundTrips() {
        ManagedSessionId parent = ManagedSessionId.newId();
        ManagedAgentSession fork = plainSession().withForkedFrom(Optional.of(parent));

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(
                ApplicationState.empty().withSessions(List.of(fork))));

        assertEquals(Optional.of(parent), decoded.sessions().get(0).forkedFrom());
    }

    @Test
    void aSessionWrittenBeforeForkedFromExistedIsNotAFork() {
        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(
                ApplicationState.empty().withSessions(List.of(plainSession()))));

        assertEquals(Optional.empty(), decoded.sessions().get(0).forkedFrom());
    }

    @Test
    void anUnparseableForkedFromCostsTheLineageNotTheSession() {
        String badLineage = Hosts.hostJson("""
                {"schemaVersion":2,"repositories":[],"sessions":[
                  {"id":"%s","repositoryId":"%s","displayName":"s","agentKind":"claude",
                   "workingDirectory":"/tmp","status":"RUNNING",
                   "createdAt":"2026-08-12T10:15:30Z","lastOpenedAt":"2026-08-12T10:15:30Z",
                   "forkedFrom":"not-a-uuid"}],"ui":{}}""".formatted(OTHER_ID, REPO_ID));

        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(badLineage));

        assertEquals(1, decoded.sessions().size(), "the session itself must survive");
        assertEquals(Optional.empty(), decoded.sessions().get(0).forkedFrom());
    }

    @Test
    void openSessionIdsAndSelectedSessionRoundTrip() {
        ManagedSessionId first = ManagedSessionId.newId();
        ManagedSessionId second = ManagedSessionId.newId();
        WorkspaceUiState ui = WorkspaceUiState.empty()
                .withOpenSessionIds(List.of(first, second))
                .withSelectedSessionId(Optional.of(first));
        ApplicationState state = ApplicationState.empty().withUi(ui);

        WorkspaceUiState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state)).ui();

        assertEquals(List.of(first, second), decoded.openSessionIds());
        assertEquals(Optional.of(first), decoded.selectedSessionId());
    }

    @Test
    void absentOpenSessionIdsAndSelectedSessionDecodeToEmpty() {
        // Documents written before session-tab restoration existed have no
        // openSessionIds / selectedSessionId members.
        String legacy = """
                {"schemaVersion":2,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK"}}""";

        WorkspaceUiState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(legacy)).ui();

        assertEquals(List.of(), decoded.openSessionIds());
        assertEquals(Optional.empty(), decoded.selectedSessionId());
    }

    @Test
    void malformedOpenSessionIdIsSkippedWithoutFailingTheState() {
        JsonValue json = JsonParser.parse("""
                {"schemaVersion":2,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK",
                       "openSessionIds":["not-a-uuid","%s"]}}
                """.formatted(OTHER_ID));

        WorkspaceUiState decoded = ApplicationStateCodec.fromJson(json).ui();

        assertEquals(1, decoded.openSessionIds().size());
        assertEquals(ManagedSessionId.of(OTHER_ID), decoded.openSessionIds().get(0));
    }

    @Test
    void malformedSelectedSessionIdDecodesToEmpty() {
        JsonValue json = JsonParser.parse("""
                {"schemaVersion":2,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK",
                       "selectedSessionId":"not-a-uuid"}}
                """);

        WorkspaceUiState decoded = ApplicationStateCodec.fromJson(json).ui();

        assertEquals(Optional.empty(), decoded.selectedSessionId());
    }

    @Test
    void aReviewScopeChoiceRoundTrips() {
        ManagedSessionId session = ManagedSessionId.newId();
        ApplicationState state = ApplicationState.empty().withUi(WorkspaceUiState.empty().withReviewScopeChoices(
                Map.of(session, SessionReviewScopes.Choice.PULL_REQUEST)));

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertEquals(SessionReviewScopes.Choice.PULL_REQUEST,
                decoded.ui().reviewScopeChoices().get(session));
    }

    @Test
    void anUnknownReviewScopeChoiceIsSkippedRatherThanFailingTheLoad() {
        // Cosmetic UI state decodes leniently: a malformed entry is dropped,
        // never a reason to declare the state file corrupt. Here the KEY
        // itself is not a parseable session id, so it names nothing and the
        // whole entry is skipped.
        JsonValue json = JsonParser.parse("""
                {"schemaVersion":2,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK",
                       "reviewScopeChoices":{"not-a-session":"SIDEWAYS"}}}
                """);

        ApplicationState decoded = ApplicationStateCodec.fromJson(json);

        assertTrue(decoded.ui().reviewScopeChoices().isEmpty());
    }

    @Test
    void anUnrecognizedReviewScopeChoiceValueDecodesAsLocal() {
        // Unlike a malformed KEY, a malformed VALUE still names a real
        // session: Choice.fromPersisted's own lenient default (LOCAL)
        // applies, and the entry is kept rather than dropped.
        JsonValue json = JsonParser.parse("""
                {"schemaVersion":2,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK",
                       "reviewScopeChoices":{"%s":"SIDEWAYS"}}}
                """.formatted(OTHER_ID));

        WorkspaceUiState decoded = ApplicationStateCodec.fromJson(json).ui();

        assertEquals(1, decoded.reviewScopeChoices().size());
        assertEquals(SessionReviewScopes.Choice.LOCAL,
                decoded.reviewScopeChoices().get(ManagedSessionId.of(OTHER_ID)));
    }

    @Test
    void hiddenReviewKeyHintsRoundTrip() {
        ApplicationState state = ApplicationState.empty()
                .withUi(WorkspaceUiState.empty().withReviewKeyHintsHidden(true));

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        assertTrue(decoded.ui().reviewKeyHintsHidden());
    }

    @Test
    void everyOtherUiChangeKeepsTheHiddenHints() {
        // Each with* rebuilds the record; one that forgot the new component
        // would silently show the hints again the next time the sidebar was
        // resized or a session tab opened.
        WorkspaceUiState hidden = WorkspaceUiState.empty().withReviewKeyHintsHidden(true);

        assertTrue(hidden.withSidebarWidth(300).reviewKeyHintsHidden());
        assertTrue(hidden.withTheme(UiTheme.LIGHT).reviewKeyHintsHidden());
        assertTrue(hidden.withUiFontSize(14).reviewKeyHintsHidden());
        assertTrue(hidden.withTerminalFontSize(14).reviewKeyHintsHidden());
        assertTrue(hidden.withOpenSessionIds(List.of()).reviewKeyHintsHidden());
        assertTrue(hidden.withSelectedSessionId(Optional.empty()).reviewKeyHintsHidden());
        assertTrue(hidden.withSelectedRepositoryId(Optional.empty()).reviewKeyHintsHidden());
        assertTrue(hidden.withExpandedRepositoryIds(Set.of()).reviewKeyHintsHidden());
        assertTrue(hidden.withReviewScopeChoices(Map.of()).reviewKeyHintsHidden());
    }

    @Test
    void theStepPanelWidthRoundTripsAndEveryOtherUiChangeKeepsIt() {
        WorkspaceUiState ui = WorkspaceUiState.empty().withReviewStepPanelWidth(512.5);

        ApplicationState decoded = ApplicationStateCodec.fromJson(
                ApplicationStateCodec.toJson(ApplicationState.empty().withUi(ui)));

        assertEquals(512.5, decoded.ui().reviewStepPanelWidth());
        assertEquals(512.5, ui.withSidebarWidth(300).reviewStepPanelWidth());
        assertEquals(512.5, ui.withTheme(UiTheme.LIGHT).reviewStepPanelWidth());
        assertEquals(512.5, ui.withReviewKeyHintsHidden(true).reviewStepPanelWidth());
        assertEquals(512.5, ui.withReviewScopeChoices(Map.of()).reviewStepPanelWidth());
        assertEquals(512.5, ui.withOpenSessionIds(List.of()).reviewStepPanelWidth());
        assertTrue(ui.withReviewStepPanelWidth(0).withReviewKeyHintsHidden(true).reviewKeyHintsHidden(),
                "and setting the width keeps the hints choice");
    }

    @Test
    void theStepPanelWidthDecodesToTheDefaultWhenAbsentOrNotAUsableNumber() {
        for (String member : new String[] {"", ",\"reviewStepPanelWidth\":\"wide\"",
                ",\"reviewStepPanelWidth\":-40", ",\"reviewStepPanelWidth\":0",
                ",\"reviewStepPanelWidth\":true"}) {
            JsonValue json = JsonParser.parse("""
                    {"schemaVersion":2,"repositories":[],"sessions":[],
                     "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                           "expandedRepositoryIds":[],"theme":"DARK"%s}}
                    """.formatted(member));

            assertEquals(0.0, ApplicationStateCodec.fromJson(json).ui().reviewStepPanelWidth(), member);
        }
    }

    @Test
    void reviewKeyHintsAreShownWhenTheMemberIsAbsentOrNotABoolean() {
        // Cosmetic, so lenient: a state file from before the strip existed, or
        // a hand-edited value, must neither fail the load nor hide anything.
        JsonValue absent = JsonParser.parse("""
                {"schemaVersion":2,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK"}}
                """);
        JsonValue malformed = JsonParser.parse("""
                {"schemaVersion":2,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                       "expandedRepositoryIds":[],"theme":"DARK",
                       "reviewKeyHintsHidden":"yes"}}
                """);

        assertFalse(ApplicationStateCodec.fromJson(absent).ui().reviewKeyHintsHidden());
        assertFalse(ApplicationStateCodec.fromJson(malformed).ui().reviewKeyHintsHidden());
    }

    @Test
    void aWorkflowRoundTripsThroughTheCodec() {
        WorkflowId workflowId = WorkflowId.newId();
        Instant created = Instant.parse("2026-08-28T10:00:00Z");
        Instant opened = Instant.parse("2026-08-28T11:30:00Z");
        WorkflowBrief brief = new WorkflowBrief("Ship the billing migration",
                "Cut over the frontend to the new API",
                java.util.Optional.of("Strangler-fig pattern"),
                java.util.Optional.empty(),
                java.util.Optional.of("Big-bang rewrite: too risky"),
                java.util.Optional.empty(),
                Instant.parse("2026-08-28T11:00:00Z"), HandoffBrief.Author.AGENT);
        Workflow workflow = new Workflow(workflowId, "billing-migration",
                WorkflowStatus.OPEN, created, opened, java.util.Optional.of(brief));

        ApplicationState state = new ApplicationState(List.of(), List.of(), List.of(workflow),
                WorkspaceUiState.empty(), List.of());
        JsonValue json = ApplicationStateCodec.toJson(state);
        ApplicationState decoded = ApplicationStateCodec.fromJson(json);

        assertEquals(1, decoded.workflows().size());
        Workflow restored = decoded.workflows().get(0);
        assertEquals(workflowId, restored.id());
        assertEquals("billing-migration", restored.title());
        assertEquals(WorkflowStatus.OPEN, restored.status());
        assertEquals(created, restored.createdAt());
        assertEquals(opened, restored.lastOpenedAt());
        assertTrue(restored.brief().isPresent());
        WorkflowBrief restoredBrief = restored.brief().get();
        assertEquals(brief.goal(), restoredBrief.goal());
        assertEquals(brief.nextStep(), restoredBrief.nextStep());
        assertEquals(brief.approach(), restoredBrief.approach());
        assertEquals(brief.ruledOut(), restoredBrief.ruledOut());
        assertEquals(brief.author(), restoredBrief.author());
    }

    @Test
    void aSessionWithAWorkflowIdRoundTrips() {
        WorkflowId workflowId = WorkflowId.newId();
        ManagedAgentSession session = new ManagedAgentSession(ManagedSessionId.newId(),
                RepositoryId.newId(), "test-session",
                new AgentBinding(AgentKind.CLAUDE, java.util.Optional.empty(), java.util.Optional.empty()),
                SessionWorkspace.inRepository(Path.of("/tmp/repo").toAbsolutePath()),
                SessionStatus.INACTIVE, Instant.parse("2026-08-28T10:00:00Z"),
                Instant.parse("2026-08-28T10:00:00Z"), java.util.Optional.empty(),
                PrLink.none(), false, java.util.Optional.empty(), false,
                java.util.Optional.of(workflowId), false);

        ApplicationState state = new ApplicationState(List.of(), List.of(session), List.of(),
                WorkspaceUiState.empty(), List.of());
        JsonValue json = ApplicationStateCodec.toJson(state);
        ApplicationState decoded = ApplicationStateCodec.fromJson(json);

        assertEquals(1, decoded.sessions().size());
        assertEquals(java.util.Optional.of(workflowId), decoded.sessions().get(0).workflowId());
    }

    @Test
    void aSessionStartedWithATaskRoundTrips() {
        ManagedAgentSession session = new ManagedAgentSession(ManagedSessionId.newId(),
                RepositoryId.newId(), "test-session",
                new AgentBinding(AgentKind.CLAUDE, java.util.Optional.empty(), java.util.Optional.empty()),
                SessionWorkspace.inRepository(Path.of("/tmp/repo").toAbsolutePath()),
                SessionStatus.INACTIVE, Instant.parse("2026-08-28T10:00:00Z"),
                Instant.parse("2026-08-28T10:00:00Z"), java.util.Optional.empty(),
                PrLink.none(), false, java.util.Optional.empty(), false,
                java.util.Optional.empty(), true);

        ApplicationState state = new ApplicationState(List.of(), List.of(session), List.of(),
                WorkspaceUiState.empty(), List.of());
        JsonValue json = ApplicationStateCodec.toJson(state);
        ApplicationState decoded = ApplicationStateCodec.fromJson(json);

        assertEquals(1, decoded.sessions().size());
        assertEquals(true, decoded.sessions().get(0).startedWithTask());
    }

    @Test
    void aFlaggedSessionRoundTripsAndAnOldOneDecodesUnflagged() {
        ManagedAgentSession session = new ManagedAgentSession(ManagedSessionId.newId(),
                RepositoryId.newId(), "test-session",
                new AgentBinding(AgentKind.CLAUDE, java.util.Optional.empty(), java.util.Optional.empty()),
                SessionWorkspace.inRepository(Path.of("/tmp/repo").toAbsolutePath()),
                SessionStatus.INACTIVE, Instant.parse("2026-08-28T10:00:00Z"),
                Instant.parse("2026-08-28T10:00:00Z"), java.util.Optional.empty(),
                PrLink.none(), false, java.util.Optional.empty()).withFlagged(true);

        ApplicationState state = new ApplicationState(List.of(), List.of(session), List.of(),
                WorkspaceUiState.empty(), List.of());
        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));
        assertTrue(decoded.sessions().get(0).flagged());

        // State written before the member existed: the session decodes, unflagged.
        JsonValue old = JsonParser.parse(Hosts.hostJson("""
                {"schemaVersion":2,"repositories":[],
                 "sessions":[{"id":"%s","repositoryId":"%s","displayName":"old-session",
                  "agentKind":"claude","agentSessionId":null,"agentSessionName":null,
                  "workingDirectory":"/tmp/repo","worktreeRoot":null,"status":"INACTIVE",
                  "createdAt":"2026-01-01T00:00:00Z","lastOpenedAt":"2026-01-01T00:00:00Z",
                  "lastExitCode":null,"prState":"NONE","prNumber":null,
                  "branchCreatedHere":false,"namePinned":false,"forkedFrom":null,"evalMode":false}],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                        "expandedRepositoryIds":[],"theme":"DARK"}}
                """.formatted(SESSION_ID, REPO_ID)));
        assertFalse(ApplicationStateCodec.fromJson(old).sessions().get(0).flagged());
    }

    @Test
    void aReviewSessionRoundTripsAndOnlyItCarriesTheMember() {
        ManagedAgentSession ordinary = new ManagedAgentSession(ManagedSessionId.newId(),
                RepositoryId.newId(), "test-session",
                new AgentBinding(AgentKind.CLAUDE, java.util.Optional.empty(), java.util.Optional.empty()),
                SessionWorkspace.inRepository(Path.of("/tmp/repo").toAbsolutePath()),
                SessionStatus.INACTIVE, Instant.parse("2026-08-28T10:00:00Z"),
                Instant.parse("2026-08-28T10:00:00Z"), java.util.Optional.empty(),
                PrLink.none(), false, java.util.Optional.empty());
        ManagedAgentSession review = ordinary.toBuilder().id(ManagedSessionId.newId()).reviewSession(true).build();

        ApplicationState state = new ApplicationState(List.of(), List.of(ordinary, review), List.of(),
                WorkspaceUiState.empty(), List.of());
        JsonValue json = ApplicationStateCodec.toJson(state);
        ApplicationState decoded = ApplicationStateCodec.fromJson(json);
        assertFalse(decoded.sessions().get(0).reviewSession());
        assertTrue(decoded.sessions().get(1).reviewSession());
        // An ordinary row keeps the byte shape it had before the member existed.
        assertEquals(1, json.toString().split("reviewSession", -1).length - 1);
    }

    @Test
    void aStateWithoutWorkflowsDecodesToAnEmptyList() {
        // Old state written before workflows existed has no "workflows" member;
        // it must decode to an empty list, not fail.
        JsonValue json = JsonParser.parse("""
                {"schemaVersion":2,"repositories":[],"sessions":[],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                        "expandedRepositoryIds":[],"theme":"DARK"}}
                """);

        ApplicationState decoded = ApplicationStateCodec.fromJson(json);
        assertTrue(decoded.workflows().isEmpty());
    }

    // ---- the workspaceBox member (AC-10) -------------------------------------

    /**
     * The byte-identity oracle for AC-10: the exact session JSON a local row
     * serialized to before the {@code workspaceBox} member existed. The pinned
     * literal must stay byte-identical after the change -- a local row neither
     * gains the member nor shifts by a byte.
     */
    @Test
    void aLocalRowSessionJsonIsByteIdenticalToBeforeTheWorkspaceBoxMember() {
        ManagedAgentSession session = new ManagedAgentSession(
                ManagedSessionId.of(SESSION_ID), RepositoryId.of(REPO_ID), "pinned session",
                new AgentBinding(AgentKind.CLAUDE, Optional.of("conv-42"), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp/repo/wd").toAbsolutePath(), Optional.of(Path.of("/tmp/repo/wt").toAbsolutePath()), true),
                SessionStatus.IDLE, Instant.EPOCH, Instant.EPOCH, Optional.of(7),
                PrLink.of(PrState.OPEN, Optional.of(128)), true, Optional.empty(),
                true, Optional.empty(), true, true);
        ApplicationState state = new ApplicationState(List.of(), List.of(session), List.of(),
                WorkspaceUiState.empty(), List.of());

        JsonObject sessionObj = (JsonObject) ((JsonArray) ((JsonObject) ApplicationStateCodec.toJson(state))
                .get("sessions")).elements().getFirst();

        assertFalse(sessionObj.has("workspaceBox"));
        String expected = Hosts.hostJson("""
                {
                  "id": "22222222-3333-4444-5555-666666666666",
                  "repositoryId": "11111111-2222-3333-4444-555555555555",
                  "displayName": "pinned session",
                  "agentKind": "claude",
                  "agentSessionId": "conv-42",
                  "agentSessionName": null,
                  "mode": "WRITES",
                  "workingDirectory": "/tmp/repo/wd",
                  "worktreeRoot": "/tmp/repo/wt",
                  "status": "IDLE",
                  "createdAt": "1970-01-01T00:00:00Z",
                  "lastOpenedAt": "1970-01-01T00:00:00Z",
                  "lastExitCode": 7,
                  "prState": "OPEN",
                  "prNumber": 128,
                  "branchCreatedHere": true,
                  "namePinned": true,
                  "forkedFrom": null,
                  "evalMode": true,
                  "workflowId": null,
                  "startedWithTask": true,
                  "flagged": true
                }
                """);
        assertEquals(expected, JsonWriter.write(sessionObj));
    }

    @Test
    void workspaceBoxRoundTripsWhenPresentAndIsOmittedWhenAbsent() {
        Repository repo = new Repository(RepositoryId.newId(), Path.of("/tmp/repo").toAbsolutePath(), "repo",
                Instant.EPOCH, Instant.EPOCH, RepositorySettings.DEFAULT);
        WorkspaceBoxBinding binding = new WorkspaceBoxBinding(
                "drydock-profiling-rt-ai-plugins", "/home/user/profiling-rt-ai-plugins");
        ManagedAgentSession remote = new ManagedAgentSession(
                ManagedSessionId.newId(), repo.id(), "box session",
                new AgentBinding(AgentKind.CLAUDE, Optional.of("conv-9"), Optional.empty()),
                new SessionWorkspace(Path.of("/tmp/repo/wd").toAbsolutePath(), Optional.empty(), true),
                SessionStatus.IDLE, Instant.EPOCH, Instant.EPOCH, Optional.empty(),
                PrLink.of(PrState.NONE, Optional.empty()), false, Optional.empty())
                .toBuilder().workspaceBox(Optional.of(binding)).build();
        ApplicationState state = new ApplicationState(List.of(repo), List.of(remote), List.of(),
                WorkspaceUiState.empty(), List.of());

        ApplicationState decoded = ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(state));

        ManagedAgentSession row = decoded.sessions().getFirst();
        assertEquals(Optional.of(binding), row.workspaceBox());
        // A remote row's working directory is derived from the binding, and
        // the decode re-derives it rather than trusting the file.
        assertEquals(binding.sshRemote().placeholderRoot(), row.workingDirectory());
        assertTrue(row.worktreeRoot().isEmpty());
        assertFalse(row.branchCreatedHere());

        // The member itself: written only when present, with name and path.
        JsonObject remoteObj = (JsonObject) ((JsonArray) ((JsonObject) ApplicationStateCodec.toJson(state))
                .get("sessions")).elements().getFirst();
        JsonObject box = (JsonObject) remoteObj.get("workspaceBox");
        assertEquals("drydock-profiling-rt-ai-plugins",
                ((JsonString) box.get("name")).value());
        assertEquals("/home/user/profiling-rt-ai-plugins",
                ((JsonString) box.get("path")).value());

        // A local row writes no member at all — the byte-identity test above
        // pins the exact local shape; this pins the presence rule.
        ApplicationState local = new ApplicationState(List.of(repo), List.of(plainSession()), List.of(),
                WorkspaceUiState.empty(), List.of());
        JsonObject localObj = (JsonObject) ((JsonArray) ((JsonObject) ApplicationStateCodec.toJson(local))
                .get("sessions")).elements().getFirst();
        assertFalse(localObj.has("workspaceBox"));
        assertTrue(ApplicationStateCodec.fromJson(ApplicationStateCodec.toJson(local))
                .sessions().getFirst().workspaceBox().isEmpty());
    }

    @Test
    void aSessionWrittenBeforeWorkspaceBoxExistedDecodesUnchangedToALocalRow() {
        // VALID_SESSION has no "workspaceBox" member at all, as every state
        // file written before this change.
        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(VALID_SESSION)));

        ManagedAgentSession row = decoded.sessions().getFirst();
        assertTrue(row.workspaceBox().isEmpty());
        assertEquals(Path.of("/tmp/repo").toAbsolutePath(), row.workingDirectory());
        assertTrue(row.worktreeRoot().isEmpty());
    }

    @Test
    void aMalformedWorkspaceBoxMemberDecodesToALocalRowWithoutFailingTheFile() {
        // Lenient like the repository "remote" member: a malformed member
        // must never cost the user their whole state file.
        String session = VALID_SESSION.replace(
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\"",
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\",\n  \"workspaceBox\": \"not-an-object\"");

        ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session)));

        assertEquals(1, decoded.sessions().size(), "the session itself must survive");
        assertTrue(decoded.sessions().getFirst().workspaceBox().isEmpty());
    }

    @Test
    void anInvalidWorkspaceBoxMemberDecodesToEmptyRatherThanFailingTheFile() {
        // Well-formed JSON carrying a binding the record rejects: a name
        // that fails the box-name guard, and a relative box path. Both are
        // the same class of failure as a malformed member (INV-22).
        String badName = VALID_SESSION.replace(
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\"",
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\",\n"
                        + "  \"workspaceBox\": {\"name\": \"Not_A_Box_Name\", \"path\": \"/home/u/clone\"}");
        String relativePath = VALID_SESSION.replace(
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\"",
                "\"lastOpenedAt\": \"2026-01-02T00:00:00Z\",\n"
                        + "  \"workspaceBox\": {\"name\": \"drydock-box\", \"path\": \"relative/clone\"}");

        for (String session : List.of(badName, relativePath)) {
            ApplicationState decoded = ApplicationStateCodec.fromJson(JsonParser.parse(sessionDocument(session)));

            assertEquals(1, decoded.sessions().size(), "the session itself must survive");
            assertTrue(decoded.sessions().getFirst().workspaceBox().isEmpty());
        }
    }

    @Test
    void aSessionWithoutAWorkflowIdDecodesAsUnaffiliated() {
        // Old state written before workflowId existed; the session must
        // decode with an empty workflowId, not fail.
        JsonValue json = JsonParser.parse(Hosts.hostJson("""
                {"schemaVersion":2,"repositories":[],
                 "sessions":[{"id":"%s","repositoryId":"%s","displayName":"old-session",
                  "agentKind":"claude","agentSessionId":null,"agentSessionName":null,
                  "workingDirectory":"/tmp/repo","worktreeRoot":null,"status":"INACTIVE",
                  "createdAt":"2026-01-01T00:00:00Z","lastOpenedAt":"2026-01-01T00:00:00Z",
                  "lastExitCode":null,"prState":"NONE","prNumber":null,
                  "branchCreatedHere":false,"namePinned":false,"forkedFrom":null,"evalMode":false}],
                 "ui":{"selectedRepositoryId":null,"sidebarWidth":288.0,
                        "expandedRepositoryIds":[],"theme":"DARK"}}
                """.formatted(SESSION_ID, REPO_ID)));

        ApplicationState decoded = ApplicationStateCodec.fromJson(json);
        assertEquals(1, decoded.sessions().size());
        assertTrue(decoded.sessions().get(0).workflowId().isEmpty());
    }
}
