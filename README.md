# Drydock

Drydock is an [IntelliJ platform](https://plugins.jetbrains.com) plugin that
runs agent CLI sessions (`claude`, `codex`, `pi`) against git worktrees from
inside the IDE. Its UX model: **one IDE window (project) per worktree**, the
agent console as a pinned editor tab in that window, and a durable session
catalog shown through IDE-native surfaces (an **Agents ▾** widget in the main
toolbar of every window, and an **Agents** tab on the Welcome screen).

## Features

- **Agent sessions in editor tabs** — the real agent CLI runs in an embedded
  terminal (`PtyCommandLine → KillableProcessHandler → TerminalExecutionConsole`),
  hosted by a custom `FileEditorProvider`. Opening a project starts nothing;
  only an explicit start does. Closing a window stops its agents.
- **Worktree-per-window flow** — new task worktrees are created from the IDE,
  each opened as its own project window with live branch and dirty-state
  awareness.
- **Git & GitHub awareness** — repository status, review, and the finish
  flow: merge locally or push + PR. Checked-out pull requests are named as the
  PRs they are, whoever opened them.
- **Review workbench** — one editor tab per project reviews a session's local
  changes or a pull request, a hunk at a time: the queue on the left, the diff
  in real IDE editors in the centre, the Outbox docked below.
  - *The step writeup* above the diff shows the tour step the current hunk
    belongs to, at the pane's full width; drag the divider under it to give
    the writeup or the diff more room.
  - *Agent findings* sit in the diff as cards under their lines, shown whole.
    Each offers **Confirm Fix** (the session is asked to fix it), **Won't
    fix** and **Challenge** (ask the agent about it); a pull request review
    also offers **Confirm Post** (it goes out with your review). **Undo**
    takes a decision back. Findings about the whole change are on the finish
    screen.
  - *Your own comments* start from the gutter "+" or **Comment on Selection**
    and are written in the diff, under the selected lines.
  - *The Outbox* lists what is waiting to be sent to the session or posted to
    the pull request; in a pull request review an item can be moved between
    the two.

  **Review PR by URL…** in the
  Drydock title bar starts a Section Review or Educational Tour for an open
  GitHub.com PR in a registered local project. It refuses a stale or modified
  PR worktree without resetting it. Sphinx is also offered when the project's
  default review agent supports it and its GitHub remotes identify the PR's
  repository unambiguously.
- **MCP tools for your sessions** — sessions Drydock starts can call back into
  the plugin: read and reply to the review comments you left on a diff, create
  worktrees and open sessions in them (bounded; a session an agent started
  cannot spawn further ones), and list registered repositories and running
  sessions.
- **Task trees** — delayed tasks with worktree placement, stacked-PR execution
  of task trees, and babysitting sessions that watch a PR while you are away.
- **Remote repositories over SSH** — register a repo on a remote host via
  ambient SSH auth; sessions run the agent on the host. Requires `git` and the
  agent CLI on the host's non-interactive PATH, a POSIX login shell, and an
  already-accepted host key.
- **Workspace boxes (experimental opt-in)** — run agent sessions on a remote
  Datadog workspace machine with persistent tmux-backed sessions.

## Building

The repository root is the plugin's Gradle build (IntelliJ Platform Gradle
Plugin 2.x, resolving IntelliJ IDEA Ultimate 2026.3 — about 1.5 GB on first
use). The build needs JDK 25 (the IDE's JBR floor):

```sh
./gradlew test buildPlugin   # the CI build
./gradlew runIde             # sandbox IDE
./gradlew verifyPlugin       # locally, before a release (extracts ~4 GB per IDE)
```

The source layout keeps the headless core provably platform-free:

- `src/main/java` — the `core` source set: headless core, zero IntelliJ
  classes on its compile classpath (proven by `compileCoreJava`, not by grep).
- `src/platform/java` + `src/platform/resources` — the `main` source set: the
  IDE glue; `plugin.xml` lives here.
- `src/test/java` — both the core suite (JUnit 5) and the platform glue tests
  (JUnit 3-style `BasePlatformTestCase`, Vintage engine), one `test` task.

## State

- `~/.drydock/` — the registered-projects list (`projects.json`, shared and
  locked across IDE configurations), user config (`config.json`), and the
  task store.
- The IDE's config directory (`<ide config>/drydock/`) — each IDE
  configuration's own state: sessions, review annotations, MCP tokens.

## CI

`.github/workflows/intellij-plugin.yml` runs the test suite and `buildPlugin`
on a Linux runner for every push to `main` and every pull request.
