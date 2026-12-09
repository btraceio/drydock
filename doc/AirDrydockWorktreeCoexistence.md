# Air and Drydock Worktree Coexistence

## Overview
Both **Air** (JetBrains' AI agent runtime) and **Drydock** (IntelliJ plugin for agentic workflows) utilize Git worktrees to manage parallel tasks and working copies. Because both tools operate on local Git repositories, defining a clear coexistence and ownership rule prevents conflicts, redundant indexing, accidental pruning, or unwanted deletion.

## Location & Naming Conventions

### Air (JetBrains Air)
- **Convention**: Air creates temporary Git worktrees for agent sessions and parallel tasks.
- **Location**: Under `~/.air/worktrees/` (by default `~/.air/worktrees/temporary/`) or paths containing `.air/worktrees`.

### Drydock
- **Convention**: Drydock creates managed worktree sessions and PR checkouts.
- **Location**: Under the user-configured worktrees directory (default `~/dev/wt/`) or repository-local `.drydock-worktrees/`.

## Ownership & Recognition Rule
1. **Air-Owned Worktrees**: Any worktree located under `~/.air/` or containing `.air/worktrees` is recognized as owned exclusively by Air.
2. **Drydock-Owned Worktrees**: Worktrees created for Drydock sessions or PR checkouts are owned by Drydock.
3. **Scan Integration**: Drydock's `WorktreeService` automatically filters out and ignores Air worktrees during its porcelain worktree scans (`git worktree list --porcelain`). Consequently:
   - Drydock never indexes, locks, prunes, or deletes Air's temporary worktrees.
   - Air's background tasks and Drydock's task/session explorer coexist on the same repository without collision.
