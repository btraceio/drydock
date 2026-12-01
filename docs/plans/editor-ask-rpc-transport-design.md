# Editor ask over a structured transport (pi rpc first)

## Problem

The "Ask Agent" flow launches every question into a full interactive agent
session in a PTY terminal console and reconstructs turn lifecycle from
side channels: provider-specific turn observers (Claude hooks, Codex rollout
files, the Pi turn-evidence extension writing receipt files), nonce fencing,
one-second polling, and an MCP round-trip (`editor_ask_answer`) as the only
answer channel. The user-visible cost: the inline card shows only coarse
status (`AWAITING` → `ANSWERED`), progress is visible only in a terminal the
user must go find, tool approvals surface in that hidden terminal, and a
whole failure class exists around reaching the answer tool ("The Drydock MCP
server is not ready…"). The maintenance cost is ~1k lines of scraping plus a
live-gate runbook that has never passed.

## Verified protocol facts (pi 1.6.0, probed live 2026-12-01)

`pi --mode rpc` is a JSONL-over-stdio protocol (docs: `rpc.md`,
`rpc-commands.md`, `json.md`, `rpc-extension-ui.md`):

- `{"id":N,"type":"prompt","message":…}` → response
  `{"command":"prompt","success":true,"data":{"disposition":"started"}}` —
  the turn-acceptance evidence. `"queued"`/`"handled"` dispositions exist;
  `"handled"` starts no run.
- Assistant text streams as `message_update` records with
  `assistantMessageEvent` of type `text_start` / `text_delta` / `text_end`;
  `text_end` carries the full block content.
- `agent_settled` (`aborted` flag) is the terminal event: no remaining
  automatic work through retries, overflow recovery, compaction, steering.
  `agent_end` is *not* terminal.
- Framing is strict LF-delimited JSONL; split only on LF bytes (pi docs
  warn that generic line readers also split on U+2028/U+2029, which are
  legal inside JSON strings). stdout is protocol-only; stderr is diagnostics.
- Resume: `--session-id <id>` pins the session (file `<ts>_<id>.jsonl`
  under pi's session root); a fresh process with `--session <id>` restores
  the conversation. Verified across processes.
- Extension UI sub-protocol: dialog methods (`select`, `confirm`, `input`,
  `editor`) block until the client answers or their own timeout fires;
  fire-and-forget methods (`notify`, `setStatus`, …) expect no answer. The
  probe answered dialogs with `{"type":"extension_ui_response",…,
  "cancelled":true}` and turns completed. A headless client MUST always
  answer dialogs promptly — an unanswered dialog without a timeout hangs
  the turn.
- `entry_appended`, `turn_start`/`turn_end` and other records also appear
  and are ignorable.

## Architecture

The stable seam is `EditorAskPorts.Launcher` plus the lane-event feed and
the answer commit point (`EditorAskCoordinator.commit`). The coordinator,
lanes, history store, records, anchors and review-tab integration are
unchanged. The transport is a *parallel* implementation of that seam — the
existing session-pipeline path stays intact and is the fallback, so this can
be scrapped without touching proven behavior.

```
EditorAskService (chooses per launch: transport? → TransportLauncher : RoutedLauncher)
    TransportLauncher implements EditorAskPorts.Launcher
        ├─ PiRpcClient        JSONL framing, id correlation, record pump
        ├─ RpcChildProcess    long-lived child host (LSP-host rules)
        └─ per-turn state:    arm marker → prompt → SUBMITTED event →
                              text deltas (streamed to the UI seam) →
                              agent_settled → END+READY event → commit
```

- **Process model.** One `pi --mode rpc` child per Q&A checkout row, kept
  alive across turns and restarted (resumed) when it exits. It follows the
  LSP-host process rules (argument list only, pipes not PTY, one framed
  reader + DEBUG stderr drainer, no lifetime timeout, bounded shutdown) and
  is therefore a new sanctioned long-lived-child shape alongside
  `LspServerProcess`.
- **Turn evidence.** The transport produces the same lane events the launch
  policy feeds today: `SUBMITTED` on prompt acceptance, `END`+`READY` on
  `agent_settled`, `ERROR` when the child dies mid-turn, cursor strictly
  increasing. Conversation identity is the pinned pi session id, proven by
  the prompt acceptance itself (no transcript sniffing). `SUBMITTED` is
  emitted on the reader thread from the prompt's own `response` record, so
  it can never be outrun by the settle path.
- **Answer delivery.** The turn's answer accumulates from `text_end` block
  contents (the wire carries the full block text) and is committed through
  the same `EditorAskAnswerDelegate.commit` seam the MCP tool uses, under
  the transport's own generation. No MCP server, no `editor_ask_answer`,
  no credential file for asks. The commit fires before `END`, so the lane
  settles ANSWERED, never NO_ANSWER. A blank or aborted turn commits
  nothing (NO_ANSWER). `get_last_assistant_text` remains a fallback option
  if the buffer ever proves insufficient; not used today.
- **Prompt rewrite.** The composed prompt still instructs the agent to call
  `editor_ask_answer` — a tool that does not exist on this path. The
  transport sends `EditorAskPrompt.toTextReply(prompt)`: same envelope,
  byte-exact, with a reply-in-text instruction. Verified live: without it
  the agent answers correctly but wastes tokens noting it cannot call the
  tool; with it the answer is clean.
- **Credential generations.** Transport generations come from a dedicated
  numeric space (base offset above any MCP generation), so the
  `Credentials.isCurrent` predicate can accept both without ambiguity.
- **Tool posture.** The child launches with an explicit read-only tool
  allowlist (e.g. `--tools read`), a deliberate tightening over the current
  terminal flow. The exact allowlist is probed before it is relied on.
- **Extension UI policy.** Dialogs are answered `cancelled: true`
  immediately (read-only ask: nothing to approve); fire-and-forget records
  are ignored.
- **Kill switch.** `EditorAskSettings` gains a transport choice; the
  default stays the session pipeline. The transport refuses (falls back
  behaviorally: the launch is refused with a reason, never silently sent
  into the old path mid-turn) rather than degrading: dispatch is per
  launch, and a checkout switches transports only between turns.

## Milestones

1. **Core (headless, zero platform classpath): DONE.** `PiRpcClient`,
   `PiRpcAskTransport`, compact `JsonWriter.writeCompact`, fixture tests
   driving a scripted fake pi over pipes (7 scenarios: settle+commit order,
   follow-up write, dialog cancellation, stop, child death, refusal, resume
   verification). `LspServerProcess` hosts the child — no new sanctioned
   shape needed.
2. **Platform wiring: DONE.** `EditorAskSettings.Transport` (pipeline
   default / pi-rpc) + settings page combo; `DispatchingLauncher` in
   `EditorAskService` routes Pi launches to the transport when chosen;
   `Credentials` accepts the transport's generation space (base 1e9, above
   MCP generations); resumability via `PiSessionStore.existsForId`.
3. **Streaming UX: DONE (first cut).** `Events.answerDelta` seam (default
   no-op), bounded (8 KB) transient preview in `EditorAskUiModel`, cleared
   when the settled record lands, rendered above the composer in the
   inline card.

## Verified live (real pi 1.6.0, 2026-12-01)

- Full turn lifecycle through the real transport class: STARTED → proven
  (real session id) → SUBMITTED → commit → END → READY; follow-up write on
  the same child delivered and settled; abort-free stop ends the execution.
- Answer quality with the rewritten prompt: clean, no tool-call noise.
- Resumability: `EXACT` for a session pi wrote under the checkout's
  canonical cwd bucket, `LOST` for an unknown id.
- Not yet covered live: the settings toggle inside the IDE (the transport
  was driven directly), the inline preview rendering with real deltas,
  concurrent B/C turns through the lane, and the kill switch mid-turn.

## Scratch criteria

Scrap the transport if any of these holds after milestone 2 with real pi:

- Turn latency or reliability is worse than the terminal path in the
  live-gate scenarios (direct turn, sequential B/C, resume).
- The pi rpc surface turns out version-fragile in ways the observers were
  not (extension UI churn, event shape drift between pi releases) — i.e.
  we would trade the live gate for a new one of equal size.
- The answer-commit generation space cannot be made unambiguous without
  coordinator changes beyond the agreed seam.

## Out of scope (decided)

- ACP transports for Claude/Codex (adapter-based, Node dependency, cold
  start risk) — the transport interface is shaped so they can slot in
  later, but nothing in this work depends on them.
- Keeping the Q&A terminal console: dropped by decision; the transcript
  lives in the history panel, fed by the streamed answer.
- Headless one-shot (`--print`) alternatives: not evaluated.
