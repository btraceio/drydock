# Running the sandbox IDE (for agents)

How to start the plugin in a real IDE, give it something to show, and look
at it. Unit and platform tests run headless and prove contracts; they do not
prove that a panel is readable, that an inlay scrolls, or that a divider
drags. For those, run the sandbox IDE.

Everything here was done on Windows from Git Bash. Paths are relative to the
checkout you build from (the repository root or a worktree).

## Start it

```sh
./gradlew runIde --console=plain > "$TEMP/runide.log" 2>&1
```

- The task does not return until the IDE is closed: run it in the
  background and do not wait on it.
- A cold start takes one to two minutes (Gradle daemon, compile, sandbox
  preparation). The IDE is up when a process whose path ends in
  `idea-2026.3-win/jbr/bin/java.exe` (under the Gradle transforms cache) has
  a main window. Its title is `<project> – Drydock Sessions`.
- The IDE's own log is `…/log_runIde/idea.log` in the sandbox (below); the
  Gradle log above carries the same WARN/ERROR lines.
- Close the IDE window to end the task. Do **not** use `./gradlew --stop`
  to end it: that stops every Gradle daemon of this version, including one
  running somebody else's sandbox IDE from another checkout.

## Where its state lives

Each checkout has its own sandbox; a new worktree starts with none.

| What | Where |
|---|---|
| IDE config, caches, plugins, logs | `.intellijPlatform/sandbox/drydock-intellij/IU-2026.3/{config,system,plugins,log}_runIde` (git-ignored; `*-test` siblings belong to `./gradlew test`) |
| Drydock's own state | `config_runIde/drydock/`: `state.json` (sessions), `annotations.json` (review findings and comments), `review-tours.json` (tours and section reviews) |
| Registered projects | `build/sandbox-projects/projects.json` (`-Ddrydock.projectsFile`, set by the `runIde` task) |
| Task store | `build/sandbox-tasks/tasks` (`-Ddrydock.tasksDirectory`) |

The sandbox never reads or writes `~/.drydock`, so it cannot disturb the
user's real sessions.

## Give it something to show

An empty sandbox opens the Welcome screen with no sessions and no review. To
get a project with a session, findings and a tour without running an agent,
seed the sandbox from a checkout that already has them, **before** starting
the IDE:

```sh
SRC=/c/sources/java/drydock          # the checkout that has the state
DST=$(pwd)                           # this checkout
S=.intellijPlatform/sandbox/drydock-intellij/IU-2026.3/config_runIde
mkdir -p "$DST/$S" "$DST/build/sandbox-projects"
(cd "$SRC/$S" && tar cf - --exclude=c.kdbx --exclude=c.pwd \
    --exclude=drydock/remote-credentials --exclude=drydock/babysit \
    --exclude=app-internal-state.db .) | (cd "$DST/$S" && tar xf -)
cp "$SRC/build/sandbox-projects/projects.json" "$DST/build/sandbox-projects/"
```

- Copy, never point two IDEs at one sandbox: the other checkout's IDE may
  be running.
- Leave the credential stores out (`c.kdbx`, `c.pwd`,
  `drydock/remote-credentials`).
- The copied state names its project by absolute path (the demo used here is
  `C:\tmp\review-demo`, a throwaway repository on branch `feature/rates`
  with one modified file). The seeded IDE reopens that same directory. Two
  IDEs can have it open at once; do not edit its files from the sandbox.
- With the copied `recentProjects.xml` the IDE opens the project straight
  away instead of the Welcome screen.

## Look at it and drive it

- **Screenshots work in the background.** With the computer-use tools,
  request access to the `java.exe` path above (it is granted as "Java", full
  tier -- it is not the installed "IntelliJ IDEA" app) and capture its window.
- **Clicks and keys do not work in the background.** The IDE is a Swing
  application: it exposes no accessibility elements to background control
  and accepts only real mouse and keyboard input. Driving it needs
  full-screen control, which the user has to approve; ask once, say which
  steps need it, and release it when done. Bring the window forward first
  (`open_application` with "Java"); the first click on a window that was not
  in front only focuses it.
- Double-click the title bar to maximize: width matters for anything that
  wraps.
- **Opening the review workbench.** Expand the session's group in the
  Drydock tool window and open the session: **Changes** on its console
  tab's strip opens the workbench, whether or not the agent runs. There is
  no need to start the agent; if you do, its CLI may stop at its own "trust
  this folder?" prompt -- leave that unanswered, the answer is the user's
  to give.
- Hide the Drydock tool window (its stripe button on the right edge) to give
  the workbench the full width.
- In the diff: drag to select, right-click, **Comment on Selection** opens
  the inline composer; the cards' links (Confirm Fix, Won't fix, Challenge,
  Undo) are ordinary clicks.
- **Closing.** Exit through the main menu: the hamburger button at the top
  left, **File**, **Exit**, then confirm. The IDE saves its settings and the
  `runIde` task ends successfully. The window's close button did not respond
  to synthetic clicks here. Stopping the process by id
  (`Stop-Process -Id <pid>`) also ends it, but the `runIde` task then
  reports a failed build and state written since the last save (a dragged
  divider's position, for one) is lost -- so anything that must survive a
  restart is checked with a menu exit.
- After a code change, stop the IDE and run `runIde` again; there is no hot
  reload.

## What to look for

Headless tests lay components out once, at the width they ask for. The real
IDE does neither, and both differences have hidden defects from the tests:

- The inlay host gives a component inlay its own width, not the one the
  component asked for (556 px of a 1031 px request in the unified viewer on
  263). Anything measured at the requested width is measured wrong.
- Text re-wraps inside a layout pass, and the invalidation that follows
  stops at the first ancestor still being validated. Layouts above keep the
  sizes they cached, so a component can stay one line too short for good.
  Look at the last line of every wrapped text.
- `System.err` from plugin code lands in the Gradle log of `runIde`; a few
  temporary prints of widths and preferred sizes settle a layout question
  faster than reasoning about it. Remove them before committing.
- An "IDE error occurred" balloon is not necessarily the plugin's: read the
  "Plugin to blame" line in `idea.log` before chasing it.

## After you are done

- Stop the sandbox IDE you started (by process id); check that no other
  `runIde` -- somebody else's, from another checkout -- went with it.
- Building and running modifies tracked files under `.gradle/` (lock and
  checksum caches). They are not part of any change:
  `git checkout -- .gradle` before committing, rebasing or switching branch.
- Report what you saw, with the screenshot, and say plainly which behaviour
  you could not reach.
