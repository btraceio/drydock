package app.drydock.state;

import app.drydock.babysit.BabysitPairing;
import app.drydock.babysit.BabysitState;
import app.drydock.babysit.Escalation;
import app.drydock.domain.AgentBinding;
import app.drydock.domain.ApplicationState;
import app.drydock.domain.HandoffBrief;
import app.drydock.agent.api.AgentKind;
import app.drydock.domain.ManagedAgentSession;
import app.drydock.domain.ManagedAgentSession.SessionPurpose;
import app.drydock.domain.ManagedSessionId;
import app.drydock.domain.ModelTiers;
import app.drydock.domain.PrLink;
import app.drydock.domain.PullRequestTarget;
import app.drydock.domain.PrState;
import app.drydock.domain.Repository;
import app.drydock.domain.RepositoryId;
import app.drydock.domain.RepositorySettings;
import app.drydock.domain.SessionMode;
import app.drydock.domain.SessionStatus;
import app.drydock.domain.SessionWorkspace;
import app.drydock.domain.SshRemote;
import app.drydock.domain.UiTheme;
import app.drydock.domain.Workflow;
import app.drydock.domain.WorkflowBrief;
import app.drydock.domain.WorkflowId;
import app.drydock.domain.WorkflowStatus;
import app.drydock.domain.WorkspaceBoxBinding;
import app.drydock.domain.WorkspaceUiState;
import app.drydock.review.SessionReviewScopes;
import app.drydock.state.json.JsonValue;
import app.drydock.state.json.JsonValue.JsonArray;
import app.drydock.state.json.JsonValue.JsonBoolean;
import app.drydock.state.json.JsonValue.JsonNumber;
import app.drydock.state.json.JsonValue.JsonObject;
import app.drydock.state.json.JsonValue.JsonString;

import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Converts between {@link ApplicationState} and its {@link JsonValue}
 * representation.
 *
 * <p>Schema (schemaVersion 2):</p>
 * <pre>{@code
 * {
 *   "schemaVersion": 2,
 *   "repositories": [
 *     {
 *       "id": "<uuid>",
 *       "root": "/absolute/normalized/path",
 *       "displayName": "...",
 *       "addedAt": "<ISO-8601 instant>",
 *       "lastOpenedAt": "<ISO-8601 instant>",
 *       "settings": {},
 *       "remote": {"host": "...", "path": "..."} (optional)
 *     }
 *   ],
 *   "sessions": [
 *     {
 *       "id": "<uuid>",
 *       "repositoryId": "<uuid>",
 *       "displayName": "...",
 *       "agentKind": "claude" | "codex" | "pi",
 *       "agentSessionId": "<string>" | null,
 *       "agentSessionName": "<string>" | null,
 *       "mode": "WRITES" | "READ_ONLY",
 *       "workingDirectory": "/absolute/normalized/path",
 *       "worktreeRoot": "/absolute/normalized/path" | null,
 *       "status": "IDLE" | "STARTING" | "RUNNING" | "STOPPING" | "FAILED" | "MISSING_WORKING_DIRECTORY" | "UNSUPPORTED_AGENT" | "INACTIVE" | "EXITED",
 *       "createdAt": "<ISO-8601 instant>",
 *       "lastOpenedAt": "<ISO-8601 instant>",
 *       "lastExitCode": <int> | null,
 *       "prState": "NONE" | "OPEN" | "MERGED",
 *       "prNumber": <int> | null,
 *       "branchCreatedHere": <boolean>,
 *       "namePinned": <boolean>,
 *       "forkedFrom": "<uuid>" | null,
 *       "evalMode": <boolean>,
 *       "workflowId": "<uuid>" | null,
 *       "startedWithTask": <boolean>,
 *       "flagged": <boolean>,
 *       "purpose": "ORDINARY" | "EDITOR_QA" (optional; present only on a non-ordinary session),
 *       "workspaceBox": {"name": "<box name>", "path": "<absolute box path>"} (optional; present only on a session that runs on a workspace box)
 *     }
 *   ],
 *   "handoffBriefs": [
 *     {
 *       "sessionId": "<uuid>",
 *       "goal": "...",
 *       "nextStep": "...",
 *       "approach": "..." | null,
 *       "decisions": "..." | null,
 *       "ruledOut": "..." | null,
 *       "corrections": "..." | null,
 *       "writtenAt": "<ISO-8601 instant>",
 *       "writtenAtCommit": "<sha>" | null,
 *       "author": "AGENT" | "HUMAN"
 *     }
 *   ],
 *   "ui": {
 *     "selectedRepositoryId": "<uuid>" | null,
 *     "sidebarWidth": 260.0,
 *     "expandedRepositoryIds": ["<uuid>", ...],
 *     "theme": "DARK" | "LIGHT",
 *     "uiFontSize": 13.0,
 *     "terminalFontSize": 13.0,
 *     "openSessionIds": ["<uuid>", ...],
 *     "selectedSessionId": "<uuid>" | null,
 *     "reviewScopeChoices": {"<uuid>": "LOCAL" | "PULL_REQUEST", ...},
 *     "reviewKeyHintsHidden": false,
 *     "reviewStepPanelWidth": 0.0
 *   }
 * }
 * }</pre>
 *
 * <p>Migration: schemaVersion 1 (Milestone 4, before {@code sessions}
 * existed) is still accepted by {@link #fromJson}. A schemaVersion-1
 * document has no {@code sessions} member at all; that is treated exactly
 * like a schemaVersion-2 document that merely omits the (optional) {@code
 * sessions} member -- it decodes to an empty session list rather than
 * failing. No other field changed shape between version 1 and 2, so no
 * further per-field migration is needed. The {@code prState}/{@code
 * prNumber} members (worktree lifecycle) were added later within version 2:
 * both decode leniently -- a document without them yields {@code NONE} /
 * empty, so no version bump was needed. The {@code remote} member (SSH
 * remote repositories) was added leniently within version 2, like
 * {@code prState}: absent or malformed decodes to null (local repo), so no
 * version bump was needed and downgrades stay non-destructive. The
 * {@code branchCreatedHere} member was likewise added leniently within
 * version 2: every session persisted before it existed did create its own
 * branch, so an absent or malformed value decodes to {@code true}, not
 * {@code false} -- the opposite default would silently stop drydock from
 * deleting branches it is responsible for. The {@code agentKind} member was
 * likewise added leniently within version 2: sessions persisted before
 * multi-agent support existed have no {@code agentKind} and decode as
 * {@link app.drydock.agent.api.AgentKind#CLAUDE}; an unrecognized value
 * (e.g. from a dropped or renamed provider) is retained but forced to
 * {@link SessionStatus#UNSUPPORTED_AGENT} rather than discarded or thrown.
 * The repository {@code settings.lastUsedAgent} member was likewise added
 * leniently within version 2: an absent or unrecognized value decodes to
 * {@link app.drydock.domain.RepositorySettings#DEFAULT} (no preference)
 * rather than throwing. The {@code namePinned} member was likewise added
 * leniently within version 2: unlike {@code branchCreatedHere}, an absent or
 * malformed value decodes to {@code false}, not {@code true} -- a session
 * persisted before this member existed was never pinned, and an unreadable
 * value must not silently lock a name a human never confirmed.
 * The persisted id/name fields were renamed from {@code claudeSessionId}/
 * {@code claudeSessionName} to {@code agentSessionId}/{@code
 * agentSessionName}; {@link #fromJson} accepts both the new and legacy
 * names for one migration window, while {@link #toJson} only ever writes
 * the new names. {@link #toJson}
 * always writes the current version. Any {@code schemaVersion} other than 1
 * or 2 is treated as malformed input (throws {@link StateDecodeException}),
 * consistent with how unknown versions were already rejected before this change.
 * The {@code evalMode} member was likewise added leniently within version 2:
 * an absent or malformed value decodes to {@code false} -- a session persisted
 * before eval mode existed was never on the eval account, and an unreadable
 * value must not silently route a session's traffic to it. No version bump
 * was needed and downgrades stay non-destructive.
 * The session {@code mode} member was likewise added leniently within version
 * 2: an absent or unrecognized value decodes to {@link SessionMode#WRITES} --
 * every session persisted before read-only sessions existed was a writing
 * session, and defaulting the other way would silently strip edit rights from
 * a session whose owner believes it still has them.
 * The {@code handoffBriefs} array and the session {@code forkedFrom} member
 * were likewise added leniently within version 2: an absent {@code
 * handoffBriefs} decodes to an empty list, an absent or unparseable {@code
 * forkedFrom} to empty (a session persisted before it existed was not a fork),
 * and {@code author} defaults to {@code AGENT} because every brief written
 * before that member existed came from {@code session_handoff}. A malformed
 * <em>brief</em> entry is dropped rather than throwing -- unlike a malformed
 * session, which still fails the decode: a session is the user's work, a brief
 * is only a note about it, so one bad note must not cost the whole state file.
 * The {@code openSessionIds} and {@code selectedSessionId} members
 * (session tab restoration) were likewise added leniently within version 2:
 * absent or malformed values decode to an empty list and no selection, so
 * no version bump was needed and older builds simply reopen with no tabs.
 * The {@code reviewScopeChoices} member (per-session Review sub-tab scope,
 * see {@code SessionReviewScopes.Choice}) was likewise added leniently
 * within version 2: an entry whose key is not a parseable {@code
 * ManagedSessionId} names no session and is dropped, while an entry whose
 * value is unrecognized still names a real session and decodes through
 * {@code Choice.fromPersisted} (which maps it to {@code LOCAL}) rather than
 * being dropped. An absent member decodes to an empty map, so no version
 * bump was needed and older builds simply ignore it.
 * The {@code reviewKeyHintsHidden} member (whether the tour's key-hints strip
 * was hidden) is likewise lenient: absent or not a boolean decodes to
 * {@code false}, hints shown. The {@code reviewStepPanelWidth} member (the width
 * the reader dragged the tour's step panel to) is lenient the same way: absent,
 * not a number, non-finite or not positive decodes to 0, the default width; the
 * view clamps a stored value at the point of use rather than rewriting it here.
 * No version bump was needed and downgrades stay non-destructive. The
 * session {@code status} values were remapped by the execution-sessions
 * migration (still within schemaVersion 2, see {@link
 * #statusFromPersisted}): {@code toJson} writes whatever the in-memory
 * status is (legacy {@code INACTIVE}/{@code EXITED} included, while older
 * callers still produce them), while {@code fromJson} normalizes through
 * that single seam — legacy {@code INACTIVE}/{@code EXITED} decode as
 * {@link SessionStatus#IDLE}, and a persisted transient {@code STARTING}/
 * {@code RUNNING}/{@code STOPPING} (written mid-run, read after a crash or
 * restart, when no execution can still be live) decodes as {@code IDLE}
 * too. No row is dropped by the migration; the durable error states
 * {@code FAILED}, {@code MISSING_WORKING_DIRECTORY} and {@code
 * UNSUPPORTED_AGENT} decode as themselves so failures stay visible.
 * Unrecognized status values still fail the decode, exactly as before.
 * The session {@code workspaceBox} member (sessions that run on a Datadog
 * workspace box) was likewise added leniently within version 2, after the
 * {@code remote} member's pattern rather than {@code statusFromPersisted}'s
 * strictness: {@link #toJson} writes it only when the binding is present,
 * and an absent, malformed, or invalid member decodes to empty (a local
 * row) rather than failing the file — so no version bump, and an older
 * build that drops the member on re-save turns the row local with its
 * placeholder path, never a rejected state file. A remote row's {@code
 * workingDirectory} is the box's deterministic placeholder root, re-derived
 * from the binding on decode rather than trusted from the file.
 * The session {@code purpose} member (why a managed row exists; see {@link
 * SessionPurpose}) was likewise added leniently within version 2, after the
 * {@code workspaceBox} member's pattern: {@link #toJson} writes it only when
 * the purpose is not {@code ORDINARY}, so every session serialized before
 * the marker existed keeps its exact previous shape, and an absent,
 * malformed, or unrecognized member decodes to {@code ORDINARY} — the rows
 * persisted before the marker existed are ordinary sessions. A Q&A row
 * downgraded by an older build therefore reopens as ordinary rather than
 * failing the file.
 * The {@code pairings} and {@code escalations} arrays (babysitting) were
 * likewise added leniently within version 2, decoded like {@code
 * handoffBriefs}: an absent member is an empty list and a malformed entry is
 * dropped. A pairing whose session ids no longer resolve is kept.</p>
 */
public final class ApplicationStateCodec {

    public static final int SCHEMA_VERSION = 2;

    /** Oldest schemaVersion {@link #fromJson} still accepts (plan section 17: migration support). */
    private static final int MIN_SUPPORTED_SCHEMA_VERSION = 1;

    private ApplicationStateCodec() {
    }

    public static JsonValue toJson(ApplicationState state) {
        JsonObject root = JsonObject.empty();
        root.put("schemaVersion", JsonNumber.of(SCHEMA_VERSION));

        List<JsonValue> repositories = new ArrayList<>();
        for (Repository repository : state.repositories()) {
            repositories.add(repositoryToJson(repository));
        }
        root.put("repositories", new JsonArray(repositories));

        List<JsonValue> sessions = new ArrayList<>();
        for (ManagedAgentSession session : state.sessions()) {
            sessions.add(sessionToJson(session));
        }
        root.put("sessions", new JsonArray(sessions));

        root.put("ui", uiToJson(state.ui()));

        List<JsonValue> workflows = new ArrayList<>();
        for (Workflow workflow : state.workflows()) {
            workflows.add(workflowToJson(workflow));
        }
        root.put("workflows", new JsonArray(workflows));

        List<JsonValue> briefs = new ArrayList<>();
        for (HandoffBrief brief : state.handoffBriefs()) {
            briefs.add(handoffBriefToJson(brief));
        }
        root.put("handoffBriefs", new JsonArray(briefs));

        List<JsonValue> pairings = new ArrayList<>();
        for (BabysitPairing pairing : state.pairings()) {
            pairings.add(pairingToJson(pairing));
        }
        root.put("pairings", new JsonArray(pairings));

        List<JsonValue> escalations = new ArrayList<>();
        for (Escalation escalation : state.escalations()) {
            escalations.add(escalationToJson(escalation));
        }
        root.put("escalations", new JsonArray(escalations));
        return root;
    }

    private static JsonValue pairingToJson(BabysitPairing pairing) {
        JsonObject obj = JsonObject.empty();
        obj.put("babysitterId", new JsonString(pairing.babysitterId().value().toString()));
        obj.put("watchedId", new JsonString(pairing.watchedId().value().toString()));
        obj.put("repositoryId", new JsonString(pairing.repositoryId().value().toString()));
        obj.put("prNumber", JsonNumber.of((long) pairing.prNumber()));
        obj.put("state", new JsonString(pairing.state().name()));
        obj.put("knownHead", optionalStringToJson(pairing.knownHead()));
        return obj;
    }

    private static JsonValue escalationToJson(Escalation escalation) {
        JsonObject obj = JsonObject.empty();
        obj.put("id", new JsonString(escalation.id().toString()));
        obj.put("watchedId", new JsonString(escalation.watchedId().value().toString()));
        obj.put("babysitterId", new JsonString(escalation.babysitterId().value().toString()));
        obj.put("prNumber", JsonNumber.of((long) escalation.prNumber()));
        obj.put("message", new JsonString(escalation.message()));
        obj.put("createdAt", new JsonString(escalation.createdAt().toString()));
        obj.put("resolved", new JsonBoolean(escalation.resolved()));
        return obj;
    }

    private static JsonValue repositoryToJson(Repository repository) {
        JsonObject obj = JsonObject.empty();
        obj.put("id", new JsonString(repository.id().value().toString()));
        obj.put("root", new JsonString(repository.root().toString()));
        obj.put("displayName", new JsonString(repository.displayName()));
        obj.put("addedAt", new JsonString(repository.addedAt().toString()));
        obj.put("lastOpenedAt", new JsonString(repository.lastOpenedAt().toString()));
        JsonObject settings = JsonObject.empty();
        repository.settings().lastUsedAgent()
                .ifPresent(a -> settings.put("lastUsedAgent", new JsonString(a.persistedName())));
        if (!repository.settings().lastUsedModels().isEmpty()) {
            JsonObject models = JsonObject.empty();
            repository.settings().lastUsedModels().forEach((kind, model) ->
                    models.put(kind.persistedName(), new JsonString(model)));
            settings.put("lastUsedModels", models);
        }
        if (!repository.settings().lastUsedTiers().isEmpty()) {
            JsonObject tiers = JsonObject.empty();
            repository.settings().lastUsedTiers().forEach((kind, tierModels) ->
                    tiers.put(kind.persistedName(), tierModelsToJson(tierModels)));
            settings.put("lastUsedTiers", tiers);
        }
        obj.put("settings", settings);
        if (repository.isRemote()) {
            JsonObject remote = JsonObject.empty();
            remote.put("host", new JsonString(repository.remote().host()));
            remote.put("path", new JsonString(repository.remote().remotePath()));
            obj.put("remote", remote);
        }
        return obj;
    }

    private static JsonValue sessionToJson(ManagedAgentSession session) {
        JsonObject obj = JsonObject.empty();
        obj.put("id", new JsonString(session.id().value().toString()));
        obj.put("repositoryId", new JsonString(session.repositoryId().value().toString()));
        obj.put("displayName", new JsonString(session.displayName()));
        obj.put("agentKind", new JsonString(session.agentKind().persistedName()));
        obj.put("agentSessionId", optionalStringToJson(session.agentSessionId()));
        obj.put("agentSessionName", optionalStringToJson(session.agentSessionName()));
        obj.put("mode", new JsonString(session.mode().persistedName()));
        obj.put("workingDirectory", new JsonString(session.workingDirectory().toString()));
        obj.put("worktreeRoot", session.worktreeRoot()
                .<JsonValue>map(p -> new JsonString(p.toString()))
                .orElse(JsonValue.JsonNull.INSTANCE));
        obj.put("status", new JsonString(session.status().name()));
        obj.put("createdAt", new JsonString(session.createdAt().toString()));
        obj.put("lastOpenedAt", new JsonString(session.lastOpenedAt().toString()));
        obj.put("lastExitCode", session.lastExitCode()
                .<JsonValue>map(code -> JsonNumber.of((long) code))
                .orElse(JsonValue.JsonNull.INSTANCE));
        obj.put("prState", new JsonString(session.prState().name()));
        obj.put("prNumber", session.prNumber()
                .<JsonValue>map(number -> JsonNumber.of((long) number))
                .orElse(JsonValue.JsonNull.INSTANCE));
        session.targetPullRequest().ifPresent(target ->
                obj.put("targetPullRequest", new JsonString(target.url())));
        obj.put("branchCreatedHere", new JsonBoolean(session.branchCreatedHere()));
        obj.put("namePinned", new JsonBoolean(session.namePinned()));
        obj.put("forkedFrom", session.forkedFrom()
                .<JsonValue>map(parent -> new JsonString(parent.value().toString()))
                .orElse(JsonValue.JsonNull.INSTANCE));
        obj.put("evalMode", new JsonBoolean(session.evalMode()));
        obj.put("workflowId", session.workflowId()
                .<JsonValue>map(w -> new JsonString(w.value().toString()))
                .orElse(JsonValue.JsonNull.INSTANCE));
        obj.put("startedWithTask", new JsonBoolean(session.startedWithTask()));
        obj.put("flagged", new JsonBoolean(session.flagged()));
        // Written only when non-ordinary (the workspaceBox member's pattern):
        // a session serialized before the purpose marker existed must keep its
        // exact previous byte shape, so ORDINARY rows gain no member at all.
        if (session.purpose() != SessionPurpose.ORDINARY) {
            obj.put("purpose", new JsonString(session.purpose().persistedName()));
        }
        // Written only when set, like purpose: every other row keeps its previous byte shape.
        if (session.reviewSession()) {
            obj.put("reviewSession", new JsonBoolean(true));
        }
        session.workspaceBox().ifPresent(binding -> {
            JsonObject box = JsonObject.empty();
            box.put("name", new JsonString(binding.boxName()));
            box.put("path", new JsonString(binding.boxWorkingPath()));
            obj.put("workspaceBox", box);
        });
        return obj;
    }

    private static JsonValue handoffBriefToJson(HandoffBrief brief) {
        JsonObject obj = JsonObject.empty();
        obj.put("sessionId", new JsonString(brief.sessionId().value().toString()));
        obj.put("goal", new JsonString(brief.goal()));
        obj.put("nextStep", new JsonString(brief.nextStep()));
        obj.put("approach", optionalStringToJson(brief.approach()));
        obj.put("decisions", optionalStringToJson(brief.decisions()));
        obj.put("ruledOut", optionalStringToJson(brief.ruledOut()));
        obj.put("corrections", optionalStringToJson(brief.corrections()));
        obj.put("writtenAt", new JsonString(brief.writtenAt().toString()));
        obj.put("writtenAtCommit", optionalStringToJson(brief.writtenAtCommit()));
        obj.put("author", new JsonString(brief.author().name()));
        return obj;
    }

    private static JsonValue workflowToJson(Workflow workflow) {
        JsonObject obj = JsonObject.empty();
        obj.put("id", new JsonString(workflow.id().value().toString()));
        obj.put("title", new JsonString(workflow.title()));
        obj.put("status", new JsonString(workflow.status().name()));
        obj.put("createdAt", new JsonString(workflow.createdAt().toString()));
        obj.put("lastOpenedAt", new JsonString(workflow.lastOpenedAt().toString()));
        obj.put("brief", workflow.brief()
                .<JsonValue>map(ApplicationStateCodec::workflowBriefToJson)
                .orElse(JsonValue.JsonNull.INSTANCE));
        return obj;
    }

    private static JsonValue workflowBriefToJson(WorkflowBrief brief) {
        JsonObject obj = JsonObject.empty();
        obj.put("goal", new JsonString(brief.goal()));
        obj.put("nextStep", new JsonString(brief.nextStep()));
        obj.put("approach", optionalStringToJson(brief.approach()));
        obj.put("decisions", optionalStringToJson(brief.decisions()));
        obj.put("ruledOut", optionalStringToJson(brief.ruledOut()));
        obj.put("corrections", optionalStringToJson(brief.corrections()));
        obj.put("writtenAt", new JsonString(brief.writtenAt().toString()));
        obj.put("author", new JsonString(brief.author().name()));
        return obj;
    }

    private static JsonValue optionalStringToJson(Optional<String> value) {
        return value.<JsonValue>map(JsonString::new).orElse(JsonValue.JsonNull.INSTANCE);
    }

    private static JsonValue uiToJson(WorkspaceUiState ui) {
        JsonObject obj = JsonObject.empty();
        JsonValue selectedRepo = ui.selectedRepositoryId()
                .<JsonValue>map(id -> new JsonString(id.value().toString()))
                .orElse(JsonValue.JsonNull.INSTANCE);
        obj.put("selectedRepositoryId", selectedRepo);
        obj.put("sidebarWidth", JsonNumber.of(ui.sidebarWidth()));

        List<JsonValue> expanded = new ArrayList<>();
        for (RepositoryId id : ui.expandedRepositoryIds()) {
            expanded.add(new JsonString(id.value().toString()));
        }
        obj.put("expandedRepositoryIds", new JsonArray(expanded));
        obj.put("theme", new JsonString(ui.theme().name()));
        obj.put("uiFontSize", JsonNumber.of(ui.uiFontSize()));
        obj.put("terminalFontSize", JsonNumber.of(ui.terminalFontSize()));

        List<JsonValue> openSessions = new ArrayList<>();
        for (ManagedSessionId id : ui.openSessionIds()) {
            openSessions.add(new JsonString(id.value().toString()));
        }
        obj.put("openSessionIds", new JsonArray(openSessions));

        JsonValue selectedSession = ui.selectedSessionId()
                .<JsonValue>map(id -> new JsonString(id.value().toString()))
                .orElse(JsonValue.JsonNull.INSTANCE);
        obj.put("selectedSessionId", selectedSession);

        JsonObject reviewScopeChoices = JsonObject.empty();
        for (Map.Entry<ManagedSessionId, SessionReviewScopes.Choice> entry : ui.reviewScopeChoices().entrySet()) {
            reviewScopeChoices.put(entry.getKey().value().toString(), new JsonString(entry.getValue().name()));
        }
        obj.put("reviewScopeChoices", reviewScopeChoices);
        obj.put("reviewKeyHintsHidden", new JsonBoolean(ui.reviewKeyHintsHidden()));
        obj.put("reviewStepPanelWidth", JsonNumber.of(ui.reviewStepPanelWidth()));
        return obj;
    }

    public static ApplicationState fromJson(JsonValue value) {
        JsonObject root = asObject(value, "root");
        int schemaVersion = readSchemaVersion(root);
        if (schemaVersion < MIN_SUPPORTED_SCHEMA_VERSION || schemaVersion > SCHEMA_VERSION) {
            throw new StateDecodeException("Unsupported schemaVersion: " + schemaVersion);
        }

        List<Repository> repositories = new ArrayList<>();
        for (JsonValue repoValue : asArray(root.get("repositories"), "repositories").elements()) {
            repositories.add(repositoryFromJson(asObject(repoValue, "repositories[]")));
        }

        // schemaVersion 1 (Milestone 4) has no "sessions" member at all; that
        // and a schemaVersion-2 document that simply omits it both decode to
        // an empty list rather than failing (migration path, see class doc).
        List<ManagedAgentSession> sessions = new ArrayList<>();
        if (root.has("sessions")) {
            for (JsonValue sessionValue : asArray(root.get("sessions"), "sessions").elements()) {
                sessions.add(sessionFromJson(asObject(sessionValue, "sessions[]")));
            }
        }

        WorkspaceUiState ui = root.has("ui")
                ? uiFromJson(asObject(root.get("ui"), "ui"))
                : WorkspaceUiState.empty();

        List<Workflow> workflows = workflowsFromJson(root);

        return new ApplicationState(repositories, sessions, workflows, ui, handoffBriefsFromJson(root),
                pairingsFromJson(root), escalationsFromJson(root));
    }

    /** Lenient like {@link #handoffBriefsFromJson}: absent yields none, a bad entry is dropped. */
    private static List<BabysitPairing> pairingsFromJson(JsonObject root) {
        if (!(root.get("pairings") instanceof JsonArray array)) {
            return List.of();
        }
        List<BabysitPairing> pairings = new ArrayList<>();
        for (JsonValue element : array.elements()) {
            pairingFromJson(element).ifPresent(pairings::add);
        }
        return List.copyOf(pairings);
    }

    /**
     * An unrecognized {@code state} drops the pairing rather than defaulting:
     * any default could resurrect a {@code STOPPED} engagement or hide an
     * {@code ESCALATED} one. {@code knownHead} (added later, same version) is
     * lenient on its own: absent, null or not a full lowercase commit id
     * decodes to empty and keeps the pairing -- the monitor re-reads the head
     * on its next poll.
     */
    private static Optional<BabysitPairing> pairingFromJson(JsonValue element) {
        if (!(element instanceof JsonObject obj)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new BabysitPairing(
                    ManagedSessionId.of(requireString(obj, "babysitterId")),
                    ManagedSessionId.of(requireString(obj, "watchedId")),
                    RepositoryId.of(requireString(obj, "repositoryId")),
                    requireInt(obj, "prNumber"),
                    BabysitState.valueOf(requireString(obj, "state")),
                    optionalString(obj, "knownHead").filter(BabysitPairing::isCommitId)));
        } catch (IllegalArgumentException | StateDecodeException e) {
            return Optional.empty();
        }
    }

    /** Lenient like {@link #handoffBriefsFromJson}: absent yields none, a bad entry is dropped. */
    private static List<Escalation> escalationsFromJson(JsonObject root) {
        if (!(root.get("escalations") instanceof JsonArray array)) {
            return List.of();
        }
        List<Escalation> escalations = new ArrayList<>();
        for (JsonValue element : array.elements()) {
            escalationFromJson(element).ifPresent(escalations::add);
        }
        return List.copyOf(escalations);
    }

    /** An absent or non-boolean {@code resolved} decodes as unresolved, so the escalation stays visible. */
    private static Optional<Escalation> escalationFromJson(JsonValue element) {
        if (!(element instanceof JsonObject obj)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Escalation(
                    UUID.fromString(requireString(obj, "id")),
                    ManagedSessionId.of(requireString(obj, "watchedId")),
                    ManagedSessionId.of(requireString(obj, "babysitterId")),
                    requireInt(obj, "prNumber"),
                    requireString(obj, "message"),
                    Instant.parse(requireString(obj, "createdAt")),
                    obj.get("resolved") instanceof JsonBoolean resolved && resolved.value()));
        } catch (IllegalArgumentException | DateTimeException | StateDecodeException e) {
            return Optional.empty();
        }
    }

    /**
     * Lenient, and unlike sessions it drops rather than throws. A session is
     * the user's work and a malformed one is worth failing loudly over; a brief
     * is a note about work, so one bad entry must not cost the whole state
     * file. Absent member (state written before this feature) yields no briefs.
     */
    private static List<HandoffBrief> handoffBriefsFromJson(JsonObject root) {
        if (!(root.get("handoffBriefs") instanceof JsonArray array)) {
            return List.of();
        }
        List<HandoffBrief> briefs = new ArrayList<>();
        for (JsonValue element : array.elements()) {
            handoffBriefFromJson(element).ifPresent(briefs::add);
        }
        return List.copyOf(briefs);
    }

    private static Optional<HandoffBrief> handoffBriefFromJson(JsonValue element) {
        if (!(element instanceof JsonObject obj)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new HandoffBrief(
                    ManagedSessionId.of(requireString(obj, "sessionId")),
                    requireString(obj, "goal"),
                    requireString(obj, "nextStep"),
                    optionalString(obj, "approach"),
                    optionalString(obj, "decisions"),
                    optionalString(obj, "ruledOut"),
                    optionalString(obj, "corrections"),
                    Instant.parse(requireString(obj, "writtenAt")),
                    optionalString(obj, "writtenAtCommit"),
                    handoffAuthorFromJson(obj)));
        } catch (IllegalArgumentException | DateTimeException | StateDecodeException e) {
            return Optional.empty();   // a bad brief costs a brief, never the state
        }
    }

    /**
     * Absent or unrecognized decodes to {@link HandoffBrief.Author#AGENT}:
     * every brief written before this member existed came from
     * {@code session_handoff}.
     */
    private static HandoffBrief.Author handoffAuthorFromJson(JsonObject obj) {
        if (obj.get("author") instanceof JsonString s) {
            for (HandoffBrief.Author author : HandoffBrief.Author.values()) {
                if (author.name().equals(s.value())) {
                    return author;
                }
            }
        }
        return HandoffBrief.Author.AGENT;
    }

    private static Repository repositoryFromJson(JsonObject obj) {
        try {
            RepositoryId id = RepositoryId.of(requireString(obj, "id"));
            Path root = Path.of(requireString(obj, "root"));
            String displayName = requireString(obj, "displayName");
            Instant addedAt = Instant.parse(requireString(obj, "addedAt"));
            Instant lastOpenedAt = Instant.parse(requireString(obj, "lastOpenedAt"));
            return new Repository(id, root, displayName, addedAt, lastOpenedAt,
                    settingsFromJson(obj), remoteFromJson(obj));
        } catch (IllegalArgumentException | DateTimeException e) {
            throw new StateDecodeException("Malformed repository entry: " + e.getMessage());
        }
    }

    /**
     * Decodes the {@code "settings"} member's {@code lastUsedAgent}, added
     * (leniently, within schemaVersion 2 — see class doc) so the UI can
     * default a new session's agent picker to whichever agent was last used
     * in this repository. Absent or unparseable decodes to {@link
     * RepositorySettings#DEFAULT} rather than failing.
     *
     * <p>Also decodes {@code lastUsedModels} — a map of agent persisted name
     * to starting model — with the same leniency: unknown agent names and
     * non-string values are skipped one entry at a time, never failing the
     * whole repository (cosmetic-UI leniency per the state-file rules).
     * {@code lastUsedTiers} (agent persisted name to a strong/mid/low object)
     * decodes with the same per-entry and per-field leniency.</p>
     */
    private static RepositorySettings settingsFromJson(JsonObject obj) {
        RepositorySettings settings = RepositorySettings.DEFAULT;
        if (obj.get("settings") instanceof JsonObject s) {
            if (s.get("lastUsedAgent") instanceof JsonString la) {
                settings = AgentKind.fromPersisted(la.value())
                        .map(settings::withLastUsedAgent)
                        .orElse(settings);
            }
            if (s.get("lastUsedModels") instanceof JsonObject models) {
                for (var entry : models.members().entrySet()) {
                    if (entry.getValue() instanceof JsonString model
                            && AgentKind.fromPersisted(entry.getKey()).isPresent()) {
                        settings = settings.withLastUsedModel(
                                AgentKind.fromPersisted(entry.getKey()).orElseThrow(),
                                Optional.of(model.value()));
                    }
                }
            }
            if (s.get("lastUsedTiers") instanceof JsonObject tierMap) {
                for (var entry : tierMap.members().entrySet()) {
                    if (entry.getValue() instanceof JsonObject tierModels
                            && AgentKind.fromPersisted(entry.getKey()).isPresent()) {
                        settings = settings.withLastUsedTiers(
                                AgentKind.fromPersisted(entry.getKey()).orElseThrow(),
                                tierModelsFromJson(tierModels));
                    }
                }
            }
        }
        return settings;
    }

    private static JsonValue tierModelsToJson(ModelTiers tiers) {
        JsonObject obj = JsonObject.empty();
        tiers.strong().ifPresent(m -> obj.put("strong", new JsonString(m)));
        tiers.mid().ifPresent(m -> obj.put("mid", new JsonString(m)));
        tiers.low().ifPresent(m -> obj.put("low", new JsonString(m)));
        return obj;
    }

    /** Lenient per-field decode: a malformed tier member is skipped, never a corrupt state file. */
    private static ModelTiers tierModelsFromJson(JsonObject obj) {
        return new ModelTiers(
                obj.get("strong") instanceof JsonString strong ? Optional.of(strong.value()) : Optional.empty(),
                obj.get("mid") instanceof JsonString mid ? Optional.of(mid.value()) : Optional.empty(),
                obj.get("low") instanceof JsonString low ? Optional.of(low.value()) : Optional.empty());
    }

    /**
     * Decodes the optional {@code "remote"} member added (leniently, within
     * schemaVersion 2 — see class doc) for SSH remote repositories. Absent
     * or malformed decodes to {@code null} (local repo) rather than
     * failing: a bad value here must never make the whole state file look
     * corrupt and cost the user every repository and session.
     */
    private static SshRemote remoteFromJson(JsonObject obj) {
        if (!(obj.get("remote") instanceof JsonObject remote)) {
            return null;
        }
        try {
            return new SshRemote(requireString(remote, "host"), requireString(remote, "path"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static ManagedAgentSession sessionFromJson(JsonObject obj) {
        try {
            ManagedSessionId id = ManagedSessionId.of(requireString(obj, "id"));
            RepositoryId repositoryId = RepositoryId.of(requireString(obj, "repositoryId"));
            String displayName = requireString(obj, "displayName");
            // Lenient-additive: sessions written before multi-agent support
            // have no agentKind and are Claude. An UNRECOGNIZED value is
            // retained but marked UNSUPPORTED_AGENT (a dropped/renamed
            // provider must not nuke the session list).
            String rawKind = obj.get("agentKind") instanceof JsonString ks ? ks.value() : null;
            Optional<AgentKind> parsedKind = rawKind == null
                    ? Optional.of(AgentKind.CLAUDE)
                    : AgentKind.fromPersisted(rawKind);
            AgentKind agentKind = parsedKind.orElse(AgentKind.CLAUDE);
            // Accept both the new and legacy field names for one migration window.
            Optional<String> agentSessionId = optionalString(obj, "agentSessionId")
                    .or(() -> optionalString(obj, "claudeSessionId"));
            Optional<String> agentSessionName = optionalString(obj, "agentSessionName")
                    .or(() -> optionalString(obj, "claudeSessionName"));
            // Lenient like namePinned, and defaulting the same way round: a
            // session persisted before read-only sessions existed was a
            // writing session, and an unrecognized mode must not silently
            // downgrade one -- a session the user believes can edit files
            // and silently cannot is the worse failure of the two.
            SessionMode mode = optionalString(obj, "mode")
                    .flatMap(SessionMode::fromPersisted)
                    .orElse(SessionMode.WRITES);
            Path workingDirectory = Path.of(requireString(obj, "workingDirectory"));
            Optional<Path> worktreeRoot = optionalString(obj, "worktreeRoot").map(Path::of);
            SessionStatus status = parsedKind.isEmpty()
                    ? SessionStatus.UNSUPPORTED_AGENT
                    : statusFromPersisted(requireString(obj, "status"));
            Instant createdAt = Instant.parse(requireString(obj, "createdAt"));
            Instant lastOpenedAt = Instant.parse(requireString(obj, "lastOpenedAt"));
            Optional<Integer> lastExitCode = obj.get("lastExitCode") instanceof JsonNumber n
                    ? Optional.of(n.asInt())
                    : Optional.empty();
            // Lenient: documents written before the worktree lifecycle
            // existed have neither member; they decode to NONE / empty.
            PrState prState = obj.get("prState") instanceof JsonString s
                    ? PrState.fromPersisted(s.value())
                    : PrState.NONE;
            Optional<Integer> prNumber = obj.get("prNumber") instanceof JsonNumber pn
                    ? Optional.of(pn.asInt())
                    : Optional.empty();
            // Lenient, like prState/remote: every session persisted before
            // this member existed did create its own branch, so an absent or
            // malformed value decodes to true. No schema bump.
            boolean branchCreatedHere = !(obj.get("branchCreatedHere") instanceof JsonBoolean b)
                    || b.value();
            // Lenient and added within schema version 2, no bump -- like
            // branchCreatedHere, but defaulting the other way: a session
            // persisted before this member existed was never pinned, and a
            // malformed value must not silently lock a name.
            boolean namePinned = obj.get("namePinned") instanceof JsonBoolean pinned && pinned.value();
            // Lenient like namePinned: a session persisted before this member
            // existed was not a fork, and an unparseable id must not discard
            // the session -- lineage is informational, the session is not.
            Optional<ManagedSessionId> forkedFrom = optionalString(obj, "forkedFrom")
                    .flatMap(ApplicationStateCodec::parseSessionId);
            // Lenient like namePinned: a session persisted before this member
            // existed was not an eval session, and a malformed value must not
            // silently put a session on the eval account.
            boolean evalMode = obj.get("evalMode") instanceof JsonBoolean em && em.value();
            // Lenient like forkedFrom: a session persisted before this member
            // existed was not part of a workflow, and an unparseable id must
            // not discard the session.
            Optional<WorkflowId> workflowId = optionalString(obj, "workflowId")
                    .flatMap(ApplicationStateCodec::parseWorkflowId);
            // Lenient like evalMode: a session persisted before this member
            // existed was started without an injected prompt, and a malformed
            // value must not silently earn it the resume prompt. No schema bump.
            boolean startedWithTask = obj.get("startedWithTask") instanceof JsonBoolean st && st.value();
            // Lenient like evalMode: a session persisted before this member
            // existed was never flagged. No schema bump.
            boolean flagged = obj.get("flagged") instanceof JsonBoolean fl && fl.value();
            // Lenient like workspaceBox: a session persisted before the
            // purpose marker existed is an ordinary session, and an absent,
            // malformed, or unrecognized value must not fail the file or
            // promote a row to a purpose it never had. No schema bump.
            SessionPurpose purpose = optionalString(obj, "purpose")
                    .flatMap(SessionPurpose::fromPersisted)
                    .orElse(SessionPurpose.ORDINARY);
            // Lenient like flagged: a session persisted before this member
            // existed was not marked as a review's. No schema bump.
            boolean reviewSession = obj.get("reviewSession") instanceof JsonBoolean rs && rs.value();
            // Lenient like remoteFromJson (the member, not the row): absent,
            // malformed, or an invalid binding decodes to empty — a local
            // row — rather than failing the whole state file.
            Optional<WorkspaceBoxBinding> workspaceBox = workspaceBoxFromJson(obj);
            // The persisted shape stays FLAT: grouping is a Java-side change,
            // and schemaVersion must not move for it.
            return new ManagedAgentSession(id, repositoryId, displayName,
                    new AgentBinding(agentKind, agentSessionId, agentSessionName, mode),
                    new SessionWorkspace(workingDirectory, worktreeRoot, branchCreatedHere),
                    status, createdAt, lastOpenedAt, lastExitCode,
                    PrLink.fromPersisted(prState, prNumber), namePinned, forkedFrom, evalMode, workflowId,
                    startedWithTask, flagged, workspaceBox,
                    optionalString(obj, "targetPullRequest").map(PullRequestTarget::fromUrl),
                    purpose, reviewSession);
        } catch (IllegalArgumentException | DateTimeException e) {
            throw new StateDecodeException("Malformed session entry: " + e.getMessage());
        }
    }

    /**
     * Decodes the optional session-level {@code "workspaceBox"} member,
     * added leniently within schemaVersion 2 (see class doc) for sessions
     * that run on a workspace box. Absent or malformed decodes to empty (a
     * local row) rather than failing, exactly like {@link #remoteFromJson}:
     * a bad value here must never make the whole state file look corrupt and
     * cost the user every repository and session. An <em>invalid</em> binding
     * (a name that fails the box-name guard, a relative path) is the same
     * class of failure and decodes the same way.
     */
    private static Optional<WorkspaceBoxBinding> workspaceBoxFromJson(JsonObject obj) {
        if (!(obj.get("workspaceBox") instanceof JsonObject box)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new WorkspaceBoxBinding(requireString(box, "name"), requireString(box, "path")));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * The single normalization seam between a persisted {@code status} wire
     * value and the in-memory {@link SessionStatus} (the execution-sessions
     * migration, plan T1). Decode-side only: {@link #toJson} writes whatever
     * the in-memory status is.
     *
     * <ul>
     * <li>Legacy durable states {@code INACTIVE} and {@code EXITED} decode
     * to {@link SessionStatus#IDLE} — the durable no-process state — so
     * every old state file stays readable without losing a row, an agent
     * id, or a workspace (AC6).</li>
     * <li>Transient execution projections {@code STARTING}, {@code RUNNING}
     * and {@code STOPPING} are only true while this process owns the live
     * execution; one that persisted survived a restart, so it decodes as
     * {@code IDLE} rather than being trusted or silently dropping the
     * row.</li>
     * <li>{@code IDLE}, {@code FAILED}, {@code MISSING_WORKING_DIRECTORY} and
     * {@code UNSUPPORTED_AGENT} are durable and decode as themselves —
     * errors stay visible error states, and a failure keeps its identity.</li>
     * <li>Anything else is malformed input and throws {@link
     * StateDecodeException}, exactly as an unrecognized enum constant did
     * before: a session's status is strict decode, unlike the cosmetic UI
     * fields.</li>
     * </ul>
     */
    static SessionStatus statusFromPersisted(String wire) {
        return switch (wire) {
            case "IDLE", "INACTIVE", "EXITED", "STARTING", "RUNNING", "STOPPING" -> SessionStatus.IDLE;
            case "FAILED" -> SessionStatus.FAILED;
            case "MISSING_WORKING_DIRECTORY" -> SessionStatus.MISSING_WORKING_DIRECTORY;
            case "UNSUPPORTED_AGENT" -> SessionStatus.UNSUPPORTED_AGENT;
            default -> throw new StateDecodeException("Unrecognized session status: " + wire);
        };
    }

    private static Optional<ManagedSessionId> parseSessionId(String value) {
        try {
            return Optional.of(ManagedSessionId.of(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static Optional<WorkflowId> parseWorkflowId(String value) {
        try {
            return Optional.of(WorkflowId.of(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * Lenient, like {@link #handoffBriefsFromJson}: a missing or malformed
     * {@code workflows} array yields an empty list rather than failing the
     * whole state file. Absent member (state written before this feature)
     * yields no workflows. No schema bump.
     */
    private static List<Workflow> workflowsFromJson(JsonObject root) {
        if (!(root.get("workflows") instanceof JsonArray array)) {
            return List.of();
        }
        List<Workflow> workflows = new ArrayList<>();
        for (JsonValue element : array.elements()) {
            workflowFromJson(element).ifPresent(workflows::add);
        }
        return List.copyOf(workflows);
    }

    private static Optional<Workflow> workflowFromJson(JsonValue element) {
        if (!(element instanceof JsonObject obj)) {
            return Optional.empty();
        }
        try {
            WorkflowId id = WorkflowId.of(requireString(obj, "id"));
            String title = requireString(obj, "title");
            WorkflowStatus status = workflowStatusFromJson(obj);
            Instant createdAt = Instant.parse(requireString(obj, "createdAt"));
            Instant lastOpenedAt = Instant.parse(requireString(obj, "lastOpenedAt"));
            Optional<WorkflowBrief> brief = workflowBriefFromJson(obj);
            return Optional.of(new Workflow(id, title, status, createdAt, lastOpenedAt, brief));
        } catch (IllegalArgumentException | DateTimeException | StateDecodeException e) {
            return Optional.empty();   // a bad workflow costs a workflow, never the state
        }
    }

    /** Absent or unrecognized decodes to {@link WorkflowStatus#OPEN}. */
    private static WorkflowStatus workflowStatusFromJson(JsonObject obj) {
        if (obj.get("status") instanceof JsonString s) {
            for (WorkflowStatus status : WorkflowStatus.values()) {
                if (status.name().equals(s.value())) {
                    return status;
                }
            }
        }
        return WorkflowStatus.OPEN;
    }

    private static Optional<WorkflowBrief> workflowBriefFromJson(JsonObject obj) {
        if (!(obj.get("brief") instanceof JsonObject briefObj)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new WorkflowBrief(
                    requireString(briefObj, "goal"),
                    requireString(briefObj, "nextStep"),
                    optionalString(briefObj, "approach"),
                    optionalString(briefObj, "decisions"),
                    optionalString(briefObj, "ruledOut"),
                    optionalString(briefObj, "corrections"),
                    Instant.parse(requireString(briefObj, "writtenAt")),
                    handoffAuthorFromJson(briefObj)));
        } catch (IllegalArgumentException | DateTimeException | StateDecodeException e) {
            return Optional.empty();
        }
    }

    private static Optional<String> optionalString(JsonObject obj, String key) {
        return obj.get(key) instanceof JsonString s ? Optional.of(s.value()) : Optional.empty();
    }

    private static WorkspaceUiState uiFromJson(JsonObject obj) {
        // Cosmetic UI fields decode leniently (like prState/theme above): a
        // malformed value here must never make the whole state file look
        // corrupt and cost the user every repository and session.
        Optional<RepositoryId> selected = Optional.empty();
        if (obj.get("selectedRepositoryId") instanceof JsonString s) {
            try {
                selected = Optional.of(RepositoryId.of(s.value()));
            } catch (IllegalArgumentException e) {
                // Malformed id: fall back to "nothing selected".
            }
        }

        double sidebarWidth = WorkspaceUiState.DEFAULT_SIDEBAR_WIDTH;
        if (obj.get("sidebarWidth") instanceof JsonNumber n) {
            sidebarWidth = n.asDouble();
        }

        Set<RepositoryId> expanded = new LinkedHashSet<>();
        if (obj.get("expandedRepositoryIds") instanceof JsonArray arr) {
            for (JsonValue element : arr.elements()) {
                if (element instanceof JsonString s) {
                    try {
                        expanded.add(RepositoryId.of(s.value()));
                    } catch (IllegalArgumentException e) {
                        // Malformed entry: skip it, keep the rest collapsed/expanded as stored.
                    }
                }
            }
        }

        // Absent in documents written before the theme existed; defaults to
        // DARK (matches WorkspaceUiState.empty()) rather than failing.
        UiTheme theme = obj.get("theme") instanceof JsonString s
                ? UiTheme.fromPersisted(s.value())
                : UiTheme.DARK;

        // Cosmetic, so lenient like sidebarWidth: absent or non-numeric
        // falls back to the design default. Deliberately NOT clamped here
        // -- ThemeManager and TerminalThemes own their ranges at the point
        // of application, so a hand-edited value is never silently rewritten.
        double uiFontSize = obj.get("uiFontSize") instanceof JsonNumber n
                ? n.asDouble()
                : WorkspaceUiState.DEFAULT_UI_FONT_SIZE;
        double terminalFontSize = obj.get("terminalFontSize") instanceof JsonNumber n
                ? n.asDouble()
                : WorkspaceUiState.DEFAULT_TERMINAL_FONT_SIZE;

        // Cosmetic: absent in documents written before session-tab
        // restoration existed; malformed ids are skipped rather than failing
        // the whole state decode.
        List<ManagedSessionId> openSessionIds = new ArrayList<>();
        if (obj.get("openSessionIds") instanceof JsonArray arr) {
            for (JsonValue element : arr.elements()) {
                if (element instanceof JsonString s) {
                    parseSessionId(s.value()).ifPresent(openSessionIds::add);
                }
            }
        }

        Optional<ManagedSessionId> selectedSessionId = Optional.empty();
        if (obj.get("selectedSessionId") instanceof JsonString s) {
            selectedSessionId = parseSessionId(s.value());
        }

        // Cosmetic, like openSessionIds above. An entry whose KEY is not a
        // parseable ManagedSessionId names nothing and is dropped entirely;
        // an entry whose VALUE is unrecognized still names a real session,
        // so it is kept and decoded through Choice.fromPersisted (which
        // maps it to LOCAL) rather than being dropped.
        Map<ManagedSessionId, SessionReviewScopes.Choice> reviewScopeChoices = new LinkedHashMap<>();
        if (obj.get("reviewScopeChoices") instanceof JsonObject choices) {
            for (Map.Entry<String, JsonValue> entry : choices.members().entrySet()) {
                Optional<ManagedSessionId> sessionId = parseSessionId(entry.getKey());
                if (sessionId.isEmpty()) {
                    continue;
                }
                String rawChoice = entry.getValue() instanceof JsonString cs ? cs.value() : null;
                reviewScopeChoices.put(sessionId.get(), SessionReviewScopes.Choice.fromPersisted(rawChoice));
            }
        }

        // Cosmetic and lenient: absent in documents written before the strip
        // existed, and anything but a boolean means "shown".
        boolean reviewKeyHintsHidden = obj.get("reviewKeyHintsHidden") instanceof JsonBoolean hidden
                && hidden.value();

        // Cosmetic and lenient too; 0 is "the default width". Clamping to what
        // the window allows is the view's job, so a hand-edited value is never
        // silently rewritten here.
        double reviewStepPanelWidth = obj.get("reviewStepPanelWidth") instanceof JsonNumber width
                && Double.isFinite(width.asDouble()) && width.asDouble() > 0
                ? width.asDouble()
                : 0;

        return new WorkspaceUiState(selected, sidebarWidth, expanded, theme, uiFontSize, terminalFontSize,
                openSessionIds, selectedSessionId, reviewScopeChoices, reviewKeyHintsHidden,
                reviewStepPanelWidth);
    }

    private static int readSchemaVersion(JsonObject root) {
        if (!(root.get("schemaVersion") instanceof JsonNumber n)) {
            throw new StateDecodeException("Missing or non-numeric schemaVersion");
        }
        try {
            return n.asInt();
        } catch (NumberFormatException e) {
            throw new StateDecodeException("Invalid schemaVersion: " + n.literal());
        }
    }

    private static String requireString(JsonObject obj, String key) {
        if (obj.get(key) instanceof JsonString s) {
            return s.value();
        }
        throw new StateDecodeException("Missing or non-string field: " + key);
    }

    private static int requireInt(JsonObject obj, String key) {
        if (obj.get(key) instanceof JsonNumber n) {
            return n.asInt();
        }
        throw new StateDecodeException("Missing or non-numeric field: " + key);
    }

    private static JsonObject asObject(JsonValue value, String what) {
        if (value instanceof JsonObject obj) {
            return obj;
        }
        throw new StateDecodeException("Expected a JSON object for " + what);
    }

    private static JsonArray asArray(JsonValue value, String what) {
        if (value instanceof JsonArray arr) {
            return arr;
        }
        throw new StateDecodeException("Expected a JSON array for " + what);
    }
}
