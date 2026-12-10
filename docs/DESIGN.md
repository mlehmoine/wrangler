# Wrangler — Design (v0.2)

An IntelliJ Platform plugin for running coding agents in parallel, one per git worktree,
with first-class worktree/branch lifecycle, live status, and a native chat view.

> Status: **all v1 design questions decided** (see §10). The §4.2.4 ACP spike is done;
> remaining unknowns are listed under *Still to verify* in §10.

---

## 1. Goals and non-goals

### Goals
1. **Worktree and branch management.** Create, adopt, name, group, archive, and clean up worktrees
   and their branches without touching the terminal.
2. **Agent progress tracking.** At a glance: which agents are working, which are blocked on
   you, which are done, what each one is doing right now.
3. **Status that you can trust.** Status comes from structured agent events plus git state,
   not from scraping terminal output.
4. **Chat windows.** A good, native rendering of each agent conversation: messages,
   tool calls, plans/todos, permission prompts, and a prompt box.

### Non-goals (deliberate)
- **No diff viewer, no merge/rebase UI, no review UI.** Wrangler's branches are ordinary git
  branches in the same repository, so IntelliJ's existing tools (Git branches popup →
  *Compare with Current*, *Show Diff*, Merge, Rebase, PR plugins) already work on them.
  Wrangler may offer a *shortcut* that calls those built-in actions, but it renders no diffs itself.
- No agent of its own. Wrangler hosts and observes external agents (Claude Code first).
- No cloud/remote execution in v1.

### 1.1 Why not Air (the gaps Wrangler exists to fix)
From day-to-day use of JetBrains Air's IDE plugin:
1. **Naming is buried or missing.** The branch name control is two levels deep in Air's
   "new task" UI, and the worktree can't be named at all. Wrangler: one prompt for a **task
   name** (or a pasted ticket URL); branch and worktree are both derived from it (§3.1).
2. **Air deletes worktrees with uncommitted changes**, including through auto-delete.
   Wrangler: **never discards uncommitted work** unless you explicitly choose to, after
   seeing exactly what will be lost (§3.6).
3. **No automated per-worktree customization.** Real projects need unique values per
   worktree, e.g. a `PORT` in `.env` so dev servers and tests don't collide. Wrangler:
   calls the project's own setup and teardown scripts with the task's context (§3.7),
   so each project decides what customization means.
4. **No one-click "open this worktree in the IDE."** Wrangler: an **Open in IDE** button on
   every task (§6.4).

### 1.2 How it's meant to be used
- You work in your **primary project window**. Each agent's chat is an editor tab there.
- Each agent normally works in its **own worktree**. At most **one** task at a time can
  instead run directly in the primary checkout (§3.8).
- The **Wrangler tool window** (left side) lists tasks by name with a status indicator,
  most recently updated first, optionally grouped into folders.
- Now and then you **open a task's worktree as its own project** to look at diffs, debug,
  or run it — using standard IntelliJ features.

---

## 2. Core concepts

| Concept | Meaning |
|---|---|
| **Repository** | The git repo of the open IntelliJ project (the "main checkout"). |
| **Task** | Wrangler's unit of work: **one working directory + one branch + zero or more agent sessions**, plus a task name, optional ticket link, and notes. The working directory is the task's own worktree (default) or, for at most one task per repository, the main checkout (§3.8). This is the thing shown in the list. |
| **Folder** | A user-created group of tasks in the tool window. Purely organizational; has no effect on git or paths. |
| **Session** | One agent conversation running in a task's worktree. Has a transcript, a state, and (usually) a resumable session id. |
| **Agent adapter** | A pluggable driver for one agent CLI (Claude Code, Codex, Gemini CLI, …). |

A task outlives its sessions: you can stop an agent, start a new one in the same worktree,
or keep the worktree around after the agent finishes.

**One agent at a time per task — decided.** Two agents editing the same worktree at once
step on each other, so a task has at most one *running* session. Earlier sessions are
kept as read-only history in the task's chat, and "New session" is enabled once the
current one has stopped. (The data model stores a list of sessions, so this could be
relaxed later, e.g. for a read-only reviewer agent, without migration.)

---

## 3. Worktree and branch management

### 3.1 Creating a task

**New Task** prompts for exactly one thing up front: the **task name**. Everything else
is derived or defaulted, and visible in a collapsed "Options" section for the rare override.

```
┌ New Wrangler Task ─────────────────────────────────────────────┐
│ Task: [https://linear.app/acme/issue/ENG-123/fix-login-r…] │
│                                                            │
│   Name      ENG-123 Fix login redirect                     │
│   Branch    jdoe/eng-123-fix-login-redirect                │
│   Worktree  ~/projects/myrepo.wrangler/eng-123-fix-login-redi… │
│   Run in    (•) New worktree   ( ) Main checkout           │
│ ▸ Options (base branch: main · agent: Claude Code · folder)│
│                                   [Cancel]  [Create Task]  │
└────────────────────────────────────────────────────────────┘
```
The preview lines update live as you type and are editable in place.

**Task name input** accepts:
- **Plain text** — "Fix login redirect" → slug `fix-login-redirect`.
- **A ticket URL** — resolved by a `TicketResolver` extension point. v1 ships a
  **Linear** resolver: a URL like `https://linear.app/<ws>/issue/ENG-123/fix-login-redirect`
  yields ID `ENG-123` and title from the URL slug, with **no API call and no token needed**.
  Optionally, with a Linear API key configured (entered by you in settings), Wrangler fetches
  the exact title instead. GitHub issues and Jira are easy later additions.
  *Verified:* Linear's issue URLs have this form. The slug is the title lowercased without
  punctuation and cut to about 60 characters, so a long title comes back shortened.

When a ticket is detected, its URL is stored on the task (link in the chat header and
tool window tooltip) and, by default (per-project setting to turn off), included in the agent's first
prompt as context.

**Derived values:**
- **Slug**: `{ticketId}-{title}` or `{title}`, lowercased, kebab-case, ASCII, max 40 chars.
- **Branch**: template, default `{user}/{slug}` (e.g. `jdoe/eng-123-fix-login-redirect`)
  (§3.3). The worktree directory does *not* get the `{user}` prefix.
- **Worktree directory**: `{repoName}.wrangler/{slug}` (§3.2).
- **Base branch**: personal override, else `.wrangler.json`, else the repository's default branch
  (what `origin/HEAD` points at, else `main`, else `master`; the local branch when there is
  one), else the main checkout's current branch. Changed under Options with a branch list
  that filters as you type.
- **Agent**: last used.

**Steps after "Create Task":**
1. `git fetch` the base if it's a remote branch (non-blocking failure).
2. `git worktree add -b <branch> <path> <base>` (or check out an existing branch, §3.3).
3. Run the project's **setup script**, if configured (§3.7). Output streams to a "Setup"
   card at the top of the task's chat. Failure marks the task `SetupFailed` but keeps
   the worktree.
4. Open the task's chat tab in the primary project and start the agent.

### 3.2 Where worktrees live — **proposed decision**

**Default: a sibling directory next to the main checkout.**
```
~/projects/
  myrepo/                     ← main checkout (the IntelliJ project)
  myrepo.wrangler/
    fix-login-redirect/       ← task worktree
    add-csv-export/
```
Template: `{repoParent}/{repoName}.wrangler/{slug}`, overridable in settings.

**Why not inside the repo** (e.g. `myrepo/.wrangler/worktrees/…`, gitignored + excluded):
- IntelliJ would index N copies of the codebase unless exclusion is perfect, and it
  would also detect each worktree as an unregistered nested VCS root and nag about it.
- Tools running in the main checkout — grep/ripgrep, an agent working on the main
  checkout, file watchers, test discovery, Gradle/webpack watch modes — would see
  duplicate sources. `.gitignore` doesn't stop most of these.
- `git clean -fdx` in the main checkout would delete every task.

**Why not a central home directory by default** (e.g. `~/.wrangler/worktrees/…`):
- Far from the repo, so harder to find in Finder/terminal.
- More likely to be on a different volume than the repo, which slows setup steps that copy
  large directories (no APFS clonefile / hardlinks across volumes).
It's kept as the **fallback** (below).

**Rules:**
1. **Paths never move.** Agents key their saved sessions on the working directory
   (e.g. Claude Code transcripts, ACP `cwd`), so moving a worktree breaks resume. Renaming
   a task or its branch does **not** rename the directory.
2. **Directory name** = the task slug at creation (§3.1); max 40 chars keeps Windows path
   lengths sane; numeric suffix on collision.
3. **Fallback:** if `{repoParent}` isn't writable (repo at a volume root, read-only parent,
   etc.), use `~/.wrangler/worktrees/{repoName}-{shortHash(repoPath)}/{slug}` and show a
   one-time notice. The hash keeps two clones of the same repo apart.
4. **Wrangler writes nothing into the worktree.** No marker files, no per-worktree git config,
   so `git status` stays exactly what the agent did. Ownership is tracked in Wrangler's task
   registry (`.idea/wrangler.xml`) and reconciled with `git worktree list --porcelain` (§3.4).
   The only exception is opt-in observed-mode hooks (§4.2.2), which go in
   `.claude/settings.local.json` (a local-only file). Wrangler checks with `git check-ignore`
   that it's ignored before writing, and refuses otherwise.
5. **Adopted worktrees stay where they are.** Worktrees created outside Wrangler can live
   anywhere; adoption never moves them.
6. **Cleanup:** removing the last task removes the now-empty `{repoName}.wrangler/` directory.
   Wrangler only ever deletes directories that `git worktree list` reports as worktrees of
   this repo — never an arbitrary path from settings.

**Known limitation:** projects that reference sibling repos by relative path
(`../shared-lib`) will break in any worktree not located next to the main checkout. Wrangler
can't fix that generally; a project's setup script (§3.7) can create symlinks if it needs them.

### 3.3 Branch naming — **decided**

**Default template: `{user}/{slug}`** → `jdoe/eng-123-fix-login-redirect`.

Why:
- On a shared remote, your branches stay together and are easy to tell apart from
  teammates'. IntelliJ's Git branches popup groups slash prefixes into folders, so all of
  your task branches collapse under one node.
- The ticket ID stays in the name (via the slug), which is what lets Linear link branches
  and PRs back to the issue.
- No tool name in the branch (`wrangler/…` was rejected): the branch belongs to you and the
  ticket, not to the tool.

**Tokens:**
| Token | Value |
|---|---|
| `{slug}` | task slug (§3.1), e.g. `eng-123-fix-login-redirect` |
| `{ticketId}` | lowercased ticket ID, e.g. `eng-123`; empty for plain-text tasks |
| `{title}` | slugged title without the ticket ID, e.g. `fix-login-redirect` |
| `{user}` | `git config user.name` (as seen from the repo, so per-repo identities work), slugged: lowercased, ASCII-transliterated, spaces → `-` (`Jane Doe` → `jane-doe`). Overridable in IDE settings. |

**Where it's set** (later wins): built-in default → `.wrangler.json` `branchTemplate` (team
convention) → personal IDE setting (per project). Plus the editable Branch field in the
New Task dialog for one-off overrides.

**Edge cases:**
- **Empty token** (no `user.name` configured, or `{ticketId}` on a plain-text task): the
  token and its adjoining separator are dropped, so the result is never `/foo` or `-foo`.
  A missing `user.name` also shows a one-time hint to set it or set the override.
- **Invalid ref names:** the result is run through `git check-ref-format --branch`;
  anything illegal (`..`, trailing `.lock`, control chars) is sanitized before display.
- **Prefix collision:** git can't create `jdoe/…` if a branch named exactly `jdoe`
  exists. The dialog detects this and explains it instead of failing at create time.
- **Branch already exists** (locally or on the remote): the dialog says so and offers
  **"Use existing branch"** (check it out into the new worktree) or a suffixed new name
  (`…-2`) — never silently.
- **Rename task** never renames the branch; "Rename branch" is a separate explicit
  action (and warns if the branch is already pushed).

### 3.4 Adoption and sync
- On project open and on file-system/VCS refresh, run `git worktree list --porcelain`
  and reconcile. Worktrees created outside Wrangler appear as **unmanaged tasks** that can be
  adopted with one click.
- Detect drift: worktree directory deleted, branch deleted/renamed, worktree `locked`
  or `prunable`. Show these as task warnings rather than failing silently.

### 3.5 Per-task git status (read-only)
Shown on every task, refreshed on VCS change events and on a slow poll:
- uncommitted file count (staged / unstaged / untracked)
- commits ahead/behind base ref, and ahead/behind upstream if tracking
- last commit subject + age
- "base has moved" indicator

This is *status*, not diffing. Clicking "N changed files" or "3 ahead" invokes IntelliJ's
built-in compare/diff action for that branch.

### 3.6 Lifecycle actions
- **Open in IDE**: open the worktree as its own project window (§6.4).
- **Open terminal** in the worktree (IDE terminal tab).
- **Rename** task (display name only; branch rename is a separate, explicit action;
  the directory never moves, §3.2).
- **Move to folder** (also drag and drop in the tool window).
- **Archive**: stop agents, keep worktree and branch, hide from the default view.
- **Remove**: see below.
- **Prune** stale worktree records.

#### Removing a task — Wrangler never discards uncommitted work on its own
Hard rules, not settings:
1. Wrangler **never** runs `git branch -D`, `git reset --hard`, `git clean`, or deletes a
   worktree directory itself. It runs `git worktree remove --force` only for an explicit,
   confirmed **Discard Changes and Remove** (below).
2. **Uncommitted-work check (a Wrangler feature, always on).** Before anything else — before
   teardown, before git — Wrangler runs `git status` in the worktree. If it has **modified,
   staged, or untracked (non-ignored) files**, Remove is blocked. The dialog lists the files and offers:
   - **Commit WIP and remove** — commits everything to the task's branch
     (`WIP (wrangler): <task name>`, with your git hooks running as normal), then removes the worktree. The
     branch and the work survive.
   - **Discard Changes and Remove…** — a second confirmation lists the files and says
     they'll be permanently deleted (the branch checkbox follows rule 4). On confirm, Wrangler
     re-checks `git status`: if any file *not* in the confirmed list has appeared, it
     refuses and shows it; otherwise it runs teardown and `git worktree remove --force`.
     Committed work on the branch is untouched.
   - **Open in IDE** — go look at it.
   - **Cancel** (the default).
3. Remove is blocked while an agent session is **Working**.
4. The **branch is kept** by default. "Also delete branch" is offered only when the branch
   is fully merged into its base (`git branch -d` semantics) — otherwise it's disabled
   with the reason shown.
5. **Order:** uncommitted-work check → project teardown script (§3.7) → `git worktree
   remove` (without `--force`, unless discarding) → optional `git branch -d`. A failure at any step stops
   the rest. If `git worktree remove` itself refuses (e.g. teardown left new untracked
   files), Wrangler shows git's message and the file list rather than forcing. The one
   exception: git refuses every worktree with submodules, so a clean one is removed with
   `--force`, but only when no submodule has changes, stashes or commits no remote has
   (`--force` deletes the submodules' repositories too). Submodule changes count as
   uncommitted work whatever `submodule.*.ignore` says.
   While a removal runs, the task's chat starts no agent and sends nothing; once removed,
   its agent is stopped and its session logs, setup logs and hooks inbox are deleted.
6. **No auto-delete by age.** Bulk cleanup ("remove merged tasks") only ever selects
   tasks that are clean, whose agent isn't busy, and whose branch is merged — and shows
   the list for confirmation. An idle agent doesn't hold a task back; it's stopped as
   part of the removal. When nothing qualifies, it says why each merged task was left out.

Ignored files (`node_modules`, build output, a copied `.env`) are deleted with the
worktree; that's expected and is what `git worktree remove` does without `--force`.

### 3.7 Worktree setup and teardown — project scripts

Wrangler makes **no assumptions** about what a worktree needs (copying `.env`, unique ports,
databases, dependency installs, IDE files, …). The project owns that logic in its own
scripts; Wrangler's job is only to **call them at the right time, with the right context,
and show what happened.**

#### Configuration
A committed **`.wrangler.json`** at the repo root names the scripts. Wrangler registers a JSON
schema for it, so editing it in IntelliJ has completion and validation.

```jsonc
{
  "branchTemplate": "{user}/{slug}",   // §3.3
  "baseBranch": "main",
  "worktree": {
    "setup":    "scripts/wrangler/setup.sh",     // run after the worktree is created
    "teardown": "scripts/wrangler/teardown.sh"   // run before the worktree is removed
  }
}
```
- Each value is a path to an executable, or an argv array (`["bash", "scripts/x.sh"]`).
  Wrangler runs it directly, not through a shell, so behavior is the same on every OS; a
  project that wants a shell writes the array that way.
- Paths resolve against the **main checkout**, so the script that runs is the current
  one even if the task's base branch predates it.
- Both entries are optional. No `.wrangler.json`, or no `worktree` section, means Wrangler
  creates and removes worktrees with plain git and runs nothing.
- **Personal override:** IDE settings (per project) can point to different scripts,
  e.g. for a repo that has no `.wrangler.json` you're allowed to commit.

#### The contract with the scripts
**Working directory:** the task's worktree.

**Environment variables** (all strings; empty if not applicable):

| Variable | Example |
|---|---|
| `WRANGLER_EVENT` | `setup` or `teardown` |
| `WRANGLER_TASK_ID` | stable unique id, e.g. `t_7f3a9c` |
| `WRANGLER_TASK_NAME` | `ENG-123 Fix login redirect` |
| `WRANGLER_TASK_SLUG` | `eng-123-fix-login-redirect` |
| `WRANGLER_TASK_NUMBER` | small integer, unique among this repo's live tasks, stable for the task's lifetime (`1`, `2`, …); reused after a task is removed. Handy for deriving per-task values (ports, DB names) without Wrangler knowing what they are. |
| `WRANGLER_BRANCH` / `WRANGLER_BASE_BRANCH` | `jdoe/eng-123-fix-login-redirect` / `main` |
| `WRANGLER_WORKTREE` | absolute path of the worktree |
| `WRANGLER_MAIN_CHECKOUT` | absolute path of the main checkout (source of gitignored files to copy) |
| `WRANGLER_TICKET_ID` / `WRANGLER_TICKET_URL` | `ENG-123` / `https://linear.app/…` |
| `WRANGLER_OUTPUT` | path to a file the script may write to (below) |

**Exit code:** `0` = success; anything else = failure.

**Output:** stdout and stderr stream live into a **Setup** (or **Teardown**) card at the
top of the task's chat, and are saved to the task's log.

**Reporting back (optional):** a script may write `KEY=VALUE` lines to `$WRANGLER_OUTPUT`.
Wrangler doesn't interpret them; it shows them as **task info** in the tool window tooltip
and chat header (e.g. `WEB_URL=http://localhost:3002`), stores them with the task, and
passes them back to the **teardown** script as `WRANGLER_INFO_<KEY>` environment variables. Keys
are limited to `[A-Z0-9_]`; values are single-line.

**Expectations documented for script authors:** setup should be idempotent (it may be
re-run via *Retry setup*); teardown should tolerate a partially set-up worktree.

#### When scripts run
- **Setup:** after `git worktree add` succeeds and before the agent starts (§3.1). The
  task shows **Setting up**; the agent isn't started until setup succeeds. On failure the
  task shows **Setup failed** with the output, the worktree is kept, and the chat offers
  *Retry setup* or *Start agent anyway*.
- **Teardown:** during Remove (§3.6), **after** the uncommitted-work check passes and
  **before** `git worktree remove`. If teardown fails, removal stops and the dialog offers
  *Retry teardown*, *Remove without teardown* (explicit; it doesn't touch your work,
  only skips the project's cleanup), or *Cancel*.
- **Adopted worktrees** (§3.4) never ran setup; on adoption Wrangler offers *Run setup now*
  (default off), both in the New Task dialog's Existing worktree option and in Adopt Worktree on
  an unmanaged worktree. The choice appears only when a setup script is configured. Removing one runs teardown only if setup ever ran under Wrangler.
- **Cancel:** a running script can be cancelled from its card; Wrangler terminates the whole
  process tree. No timeout by default (installs can be slow); an optional timeout is a
  per-project setting.

#### Safety
- Scripts come from the repository, so they are code from whoever wrote the repo. Wrangler
  runs them **only in trusted projects** (IntelliJ's own project-trust mechanism), and
  asks once before the first run, and again whenever the configured script path changes.
- Wrangler itself still writes nothing into the worktree (§3.2); whatever a script writes is
  the project's business.
- The uncommitted-work protection is **Wrangler's**, not the script's (§3.6): it runs before
  teardown, and nothing in `.wrangler.json` can disable it.

### 3.8 Tasks in the main checkout — one at a time

Sometimes you want the agent working directly in your primary project: a quick fix, or
work that needs the main checkout's running services or local state. A task can be
created with **Run in: Main checkout** instead of a new worktree.

**The one-at-a-time rule.** Per repository, at most one task may hold the main checkout.
- In the New Task dialog the *Main checkout* option is disabled while another task holds
  it, with the holder's name and a link to it ("In use by *ENG-131 Add CSV export*").
- The claim is held from creation until the task is **finished** (removed) or
  **archived**. Neither is allowed while its agent is Working.
- Worktree tasks are unaffected and can run alongside it as usual.

**Branch.** Wrangler does not switch branches in your main checkout behind your back.
- Default: the task works on **whatever branch is currently checked out**. The dialog
  shows it ("Branch: main (current)"); branch template and base branch are hidden.
- Option: **Create and check out a new branch** (from the template, §3.3). Only offered
  when the main checkout is clean; otherwise it's disabled with the reason shown. Wrangler
  never stashes or carries changes across a checkout for you.
- Wrangler records the branch at start. If the checked-out branch changes while the task
  is active (you switched it), the task shows a **"branch changed"** warning, and Wrangler
  asks before sending the next prompt.

**What differs from a worktree task:**

| | Worktree task | Main-checkout task |
|---|---|---|
| Directory | new `{repoName}.wrangler/{slug}` | the open project's root |
| Branch | new, from template | current branch (or new, if clean) |
| Setup / teardown scripts (§3.7) | run | **not run** — the main checkout is already set up |
| `WRANGLER_TASK_NUMBER` | assigned | not assigned |
| Open in IDE (§6.4) | opens/focuses worktree window | not shown — it's already this window |
| Finishing the task | removes the worktree (§3.6) | **only ends the task record.** Wrangler touches no files and deletes no branch; the work stays in your checkout. No uncommitted-work check is needed because nothing is deleted. |

**Editor safety — the agent is editing files you may have open.** Unlike worktrees,
these files are live in your IDE, possibly with unsaved changes.
- Before each prompt is sent, Wrangler saves all open documents of the project, so the agent
  sees what you see.
- If the agent advertises use of client file operations, main-checkout sessions route
  reads and writes **through IntelliJ documents** (§4.2.1), so edits land in open editors,
  appear in local history and undo, and never silently overwrite an unsaved buffer.
- Otherwise Wrangler refreshes the files the agent reports touching right after each tool
  call; IntelliJ's normal "file changed on disk" handling applies. This is what happens with
  Claude Code: its ACP connector never uses client file operations, even when offered.
- Local History gets a labeled checkpoint ("Wrangler: before ENG-123 turn 4") at the start of
  every agent turn, so any turn can be rolled back with standard IntelliJ tools.

**In the UI:** the task row in the tool window and its chat tab carry a small **"main"**
badge, so it's always clear which agent is touching your working copy.

**Not in v1:** moving a task between the main checkout and a worktree after creation.

---

## 4. Agent integration

### 4.1 Adapter SPI
Agents plug in through an extension point so Claude Code is not hard-wired:

```kotlin
interface AgentAdapter {
    val id: String                       // "claude-code"
    val displayName: String
    fun isAvailable(): Availability      // CLI found? version OK?
    suspend fun start(spec: SessionSpec): AgentSession   // cwd = worktree
    suspend fun resume(spec: SessionSpec, sessionId: String): AgentSession
}

interface AgentSession {
    val events: Flow<AgentEvent>         // normalized stream (see 4.3)
    suspend fun sendPrompt(text: String, attachments: List<Attachment> = emptyList())
    suspend fun answerPermission(requestId: String, decision: PermissionDecision)
    suspend fun interrupt()
    suspend fun stop()
}
```

### 4.2 How Wrangler talks to agents — **proposed decision**

Options considered:

| Option | Pros | Cons |
|---|---|---|
| **A. Agent Client Protocol (ACP)** over stdio | Structured messages, tool calls, plan updates, permission requests. One protocol for Claude Code, Codex, Gemini CLI, Junie. Same agent binaries JetBrains' ACP registry installs. | Fidelity depends on each agent's ACP bridge; agent-specific extras may not surface. |
| **B. Native headless mode per agent** (e.g. Claude Code `-p --output-format stream-json --input-format stream-json`) | Full fidelity, no bridge. | One parser per agent; formats drift between versions; permission prompts in headless Claude need a `--permission-prompt-tool` MCP shim. |
| **C. Run the CLI in a terminal and observe** via hooks and transcript files | You get the real TUI; covers sessions started by hand. | Read-only chat; input means typing into a terminal. |

**Decision: two modes, one event model.**
- **Managed mode = ACP (A).** Every chat window Wrangler renders is backed by an ACP session.
- **Observed mode = hooks + transcripts (C).** Status only (plus a read-only transcript),
  for agents you start yourself in a task's terminal.
- **B is not built** unless a specific agent's ACP bridge proves inadequate; the adapter
  SPI (§4.1) leaves room for it.

Both modes produce the normalized events in §4.3, so the status model and task list don't
care which mode a session is in.

### 4.2.1 Managed mode (ACP) details

**Transport.** Spawn the agent's ACP entry point as a child process with `cwd` = worktree;
JSON-RPC 2.0, newline-delimited over stdin/stdout; stderr captured to the session log.
One process per session. Wrangler implements the ACP *client* side in Kotlin (thin: it's
JSON-RPC + typed messages; use kotlinx.serialization, no Node dependency in Wrangler itself).

**Agent discovery.** An agent is `{id, name, command, args, env}`. Sources, listed in this order:
1. Built in: **Claude Code** (`claude-code`), with Wrangler's own Claude settings (Claude in Chrome).
2. **ACP Registry** agents the user added in Settings → Tools → Wrangler → Agents (`registry:<id>`).
   The registry's `registry.json` is cached in `<system>/wrangler/acp-registry.json` and refreshed
   in the background once a day, so agents start offline. Each launch uses the version the cached
   registry lists. A binary distribution for the current platform is preferred, since it needs no
   runtime. It is downloaded to `<system>/wrangler/agents/<id>/<version>/`, checked against the
   registry's SHA-256 when given, and unpacked (zip, or tar via the system `tar`). The previous
   version is kept for chats still running it. Otherwise `npx -y <package>` or `uvx <package>`. The
   registry's Claude entry (`claude-acp`) is hidden: the built-in adapter covers it.
3. **Custom** agents: a name, command, arguments and environment, set in the same page (`custom:<name>`).
4. `~/.jetbrains/acp.json` — agents the user already configured for JetBrains AI Assistant.

**Sign-in.** When `session/new` (or resume) fails with ACP's `auth_required` (-32000) and the agent
listed `authMethods` in `initialize`, Wrangler asks which method to use. An `agent` method is
completed with `authenticate { methodId }`, then the session is created again. A `terminal`
method runs the agent's own command with the method's `args` in an IDE terminal, and an `env_var`
method names the variables to set. Both end the attempt with a note to send the message again,
because the agent must restart to see the result.

**Per-agent memory.** The modes, models and effort levels an agent reports are remembered per
agent id (app settings), so a chat's menus are right before its agent starts, including after
switching agents. Claude Code's modes are known before it first runs.
Reusing the JetBrains platform's own internal ACP client is *not* planned: it isn't a public
API and would tie us to its UI decisions.

**Claude in Chrome.** Under the SDK, which the ACP adapter runs Claude Code through, Claude
Code ignores its own "Enabled by default" setting for Claude in Chrome and connects the
browser only with `--chrome` or `CLAUDE_CODE_ENABLE_CFC=1`. Wrangler therefore sets
`CLAUDE_CODE_ENABLE_CFC` (`1` or `0`) on every agent it launches, from the setting
Tools → Wrangler → Claude in Chrome: *Same as Claude Code's "Enabled by default"* (the default:
`claudeInChromeDefaultEnabled` in `~/.claude.json`, or `$CLAUDE_CONFIG_DIR/.claude.json`),
*Always on*, or *Off*. An `acp.json` entry's own `env` still wins. It applies to agents
started after the change.

**Lifecycle mapping:**

| Wrangler action | ACP |
|---|---|
| Start session | `initialize` → `session/new { cwd: <worktree>, mcpServers }` |
| Send prompt | `session/prompt` (resolves when the turn ends, with a stop reason) |
| Streaming output | `session/update` notifications: message chunks, `tool_call` / `tool_call_update`, `plan`, mode changes |
| Permission prompt | agent → client `session/request_permission`; Wrangler shows inline card, replies with the chosen option |
| Interrupt | `session/cancel` |
| Reopen after IDE restart | `session/resume` if the agent advertises it (no replay — we have our own event log); else `session/load` (replays history; Wrangler de-dupes against its log); else start fresh and mark old session read-only |
| Stop | close stdin, then terminate process tree after a grace period |

**Client capabilities Wrangler advertises (v1):**
- `fs.readTextFile` / `fs.writeTextFile`:
  - **Worktree tasks: not advertised.** Agents read/write the worktree directly.
    Worktrees are normally not open in the IDE (§6.4), so routing through IDE documents
    buys little and adds risk. Wrangler refreshes the VFS for the worktree on
    `tool_call_update` events of kind edit/delete/move so IntelliJ's git status stays current.
  - **Main-checkout task: advertised** (§3.8). Reads return the current editor content
    (including unsaved changes); writes go through IntelliJ documents with undo and Local
    History. Writes are restricted to paths inside the project root.
- `terminal/*`: **not advertised** in v1; agents run commands themselves. Revisit later to
  show agent commands in real IDE terminal tabs.

**Permissions.**
- Default: every request becomes an inline card + "Needs attention" task status (§5.2).
- Per-task permission mode (Ask / Accept edits / Bypass) when the agent exposes ACP
  session modes; Wrangler surfaces the agent's modes rather than inventing its own.
- Wrangler never auto-approves on its own initiative. A request outstanding while the IDE is
  closed is simply re-shown (or the session is cancelled) on reopen.

**MCP passthrough.** `session/new` accepts `mcpServers`; Wrangler passes the servers in the
repository's `.mcp.json` (setting, on by default), so every agent gets the project's tools. Agents
that read `.mcp.json` themselves (Claude Code) get none, to avoid duplicates. Its stdio servers
are commands from the repository, so they get the same checks as setup scripts (§3.7): a trusted
project, and approval of the file's current content. http/sse servers go only to agents whose
`mcpCapabilities` support them.

**Failure handling.** Process exit without `SessionEnded` → `Failed` with last stderr lines.
Malformed messages are logged and skipped, not fatal. Version/capability mismatch at
`initialize` → task shows "agent incompatible" with the reported versions.

### 4.2.2 Observed mode (hooks + transcripts)

For when you run e.g. `claude` yourself in a task's terminal.
- **Claude Code:** Wrangler can write lifecycle hooks (`SessionStart`, `UserPromptSubmit`,
  `PreToolUse`, `PostToolUse`, `Notification`, `Stop`, `SessionEnd`) into the worktree's
  `.claude/settings.local.json` (opt-in, and only in worktrees Wrangler manages). Each hook
  runs a tiny command that writes the event to a per-task inbox directory under Wrangler's
  cache dir, outside the worktree so it never shows up in git status. Wrangler watches the
  directory. **Files, not a localhost socket (decided):** no port to manage, nothing listening
  on the network, and events written while the IDE is closed are picked up on reopen.
  That yields Working / Needs attention / Idle reliably.
- *Built:* the **Watch Agents in Terminal** task action adds and removes these hooks, and
  `.claude/settings.local.json` is added to the repository's `info/exclude` when git doesn't
  already ignore it, so it never blocks Remove. The settings file is replaced atomically, and
  never written through a link that leads outside the worktree.
  - One file per event, written to a `mktemp` file and renamed to `.json`: hooks that run at
    the same time (parallel tool calls) can't mix their output, and Wrangler never reads half
    an event. Its modification time is the event's time; Wrangler deletes each file once read.
  - Claude Code that Wrangler runs in a chat reads the same settings, so its agents run with
    `WRANGLER_CHAT=1` and the hook does nothing there. The hook always reads all of its input,
    even when it does nothing: Claude Code's write to the hook would fail otherwise.
  - The settings file is rewritten only when Wrangler's hooks in it aren't current.
  - A session that ends without `SessionEnd` (terminal closed, process killed) is noticed
    by process detection: no Claude Code process in the worktree on two checks in a row. A
    check that couldn't run (`lsof` failed or hung) doesn't count.
  - Todo progress comes from `TodoWrite` in `PreToolUse`. A chat Wrangler runs for the task
    takes precedence over the terminal's status.
- **Transcript tailing:** read the agent's own JSONL transcript for the worktree to show a
  read-only conversation and todo progress. *Built:* the transcript named by the hooks is
  followed from its last 1 MB and shown read-only below the chat's own conversation; the
  last reply goes to the task list. Treated as best-effort: format is not a public contract,
  so parsing failures degrade to status-only, never crash.
- Other agents: status via their hook systems where they exist; otherwise "running /
  exited" from process detection only. *Built:* process detection only (Gemini CLI, Codex,
  OpenCode, Cursor Agent, Aider, Goose, Amp, Qwen Code, Copilot CLI and others), by your
  processes whose working directory is in the worktree; not on Windows.
- Starting a chat's agent while one runs in the terminal asks first: two agents would
  change the same files at once.

### 4.2.3 Moving between modes
Claude Code's ACP bridge and its CLI share session storage, so a managed session can be
continued in a terminal (`claude --resume <id>`) and vice versa. Wrangler offers
**"Continue in terminal"** (stops the ACP process, opens a terminal tab with resume) and
**"Take over in chat"** (after the terminal session ends, resume it over ACP).
*Verified* (claude-agent-acp 0.107.0): a new ACP session's id is passed to the SDK as the
session id, so its transcript is `~/.claude/projects/<project>/<id>.jsonl` and
`claude --resume <id>` continues it. The exception is the adapter's "clear context" restart
after a plan, which uses a fresh internal id; Continue in Terminal checks the transcript
exists. *Built:* both actions. Take over replays the session's history into the chat
(`session/load` with updates shown), replacing any earlier copy of it in the chat's log.

### 4.2.4 Spike before M2
A 1–2 day throwaway spike to de-risk the choice:
1. Kotlin ACP client against the Claude Code ACP bridge: new → prompt → tool calls →
   permission → cancel → resume after process restart.
2. Record which `session/update` kinds it emits (plans? tool call locations?) and
   keep the recordings as test fixtures for the reducer (§6.3).
3. Confirm session-id sharing for §4.2.3.
4. Confirm ACP and Compose/Jewel work as expected on the 2026.2 baseline (§8).
Exit criteria: Claude Code produces enough events for the §5.1 state machine.

*Findings (claude-agent-acp 0.107.0, from its source):*
- Session ids: a new session's id is the Claude Code session id, so `claude --resume <id>`
  works on it (§4.2.3). The one exception is the plan-mode "clear context" restart, which
  starts a fresh id.
- Plans: Claude Code's todo list (its TodoWrite tool) becomes a `plan` update with
  `{content, status, priority}` entries, mapped to `PlanUpdated`. There's a plan only when
  Claude writes a todo list, so many turns have none. Wrangler doesn't advertise the `plan`
  client capability, so it gets this plain form; a subagent's todo list then replaces the
  main one. Covered by tests (`AgentsTest`, `AgentRegistryTest`).

### 4.3 Normalized event model
Everything the UI shows is derived from one event stream per session:

- `SessionStarted(sessionId, model)` / `SessionEnded(reason, exitCode)`
- `UserMessage`, `AssistantMessageDelta`, `AssistantMessage`
- `ToolCallStarted(id, kind, title, target)` / `ToolCallFinished(id, status, summary)`
- `PlanUpdated(items: List<PlanItem(text, status)>)`  ← todo lists
- `PermissionRequested(id, tool, details, options)` / `PermissionResolved`
- `Usage(tokens, cost?)`
- `Error(message, recoverable)`

Events are appended to a per-session log on disk, so the chat survives IDE restarts
and tasks can show history even if the agent's own transcript is gone.

---

## 5. Status model

### 5.1 Session state machine
```
Starting → Working ⇄ AwaitingPermission
              ↓  ↑
            Idle (turn complete, waiting for your next prompt)
              ↓
   Exited(ok) | Failed(error) | Stopped(by user)
```
Derived purely from events (§4.3); never from timers or output scraping. A `Stalled`
flag is overlaid when `Working` has produced no event for a configurable time.

### 5.2 Task status (the indicator in the list)
Task status = most urgent of its active session state + setup + git/worktree warnings.
Status drives the **indicator icon and notifications, not the sort order** (the list is
sorted by recency, §6.1).

| Indicator | Status | Meaning |
|---|---|---|
| 🟠 | **Needs attention** | permission request, question, or error |
| 🔵 | **Done, unread** | finished its turn since you last opened the chat |
| ⚪ | **Idle** | finished, and you've seen it |
| ◐ (animated) | **Working** | tooltip shows current activity, e.g. "Running `./gradlew test`" |
| ⏸ | **Stalled** | working, but no events for N minutes |
| 🔧 | **Setting up** / **Setup failed** | §3.7 |
| ▫ | **No agent** / **Archived** | |

(The icons are Wrangler's own theme-aware SVGs, `icons/status/`; Working and Setting up use the
platform's animated spinner. Emoji are just for this doc.)

**"Updated"** for sorting = the last meaningful event on the task: an agent message or
tool call, a status change, your prompt, or a new commit on its branch. Git polling with
no change does not count.

### 5.3 Progress
- Plan/todo progress from `PlanUpdated`: "4/7", with the current item named.
- Elapsed time in the current turn, total session time, token usage.
- Activity sparkline or last-N tool calls (optional, v2).

### 5.3a Sub-agents
Claude Code's sub-agents (its Agent tool, formerly Task) are told over ACP without any opt-in:
- The Agent call is an ordinary tool call (`_meta.claudeCode.toolName` = `Agent`), titled with
  the sub-agent's description, and in progress until the sub-agent is done.
- Everything the sub-agent does comes in the same `session/update` stream, tagged
  `_meta.claudeCode.parentToolUseId` = that call's id. Its tool calls keep the tag
  (`ToolCallStarted.parentId`); its messages and thoughts are dropped, since its report comes
  back as the Agent call's result.
- *Built:* the chat shows a sub-agent's calls inside its Agent card ("Sub-agent", with what
  it's doing now while collapsed). The task row shows how many sub-agents are at work
  ("2 sub-agents"); its details list each with its current tool (at most three); so does
  the tooltip. A sub-agent is at work while its Agent call is, or, launched in the background,
  while one of its calls is.
- Terminal sessions (§4.2.2): from the hooks, `PreToolUse` to `PostToolUse` of each Agent call
  (by `tool_use_id`); a background sub-agent isn't seen once launched.
- Not used: the adapter's native sub-agent sessions (an ACP RFD, offered when the client
  declares `clientCapabilities.subagents`): each sub-agent as a session of its own with a work
  state. Worth revisiting once the RFD is settled.

### 5.3b Background work and turns of the agent's own
Claude Code can leave a command running in the background (Bash `run_in_background`, Monitor)
and carry on when it finishes. Over plain ACP:
- The Bash call completes at once ("Command running in background with ID: …"); nothing is
  told while the process runs.
- When it finishes, the agent takes a turn by itself, after its prompt has returned: messages
  and tool calls arrive with no prompt in flight. Every turn ends with a `usage_update` that
  carries `cost`; an autonomous one also carries `_meta._claude/origin.kind` = `task-notification`.
- *Built (`AutonomousTurns`):* output with no prompt in flight opens a turn
  (`TurnStarted(autonomous)`: Working, and the chat notes "The agent carried on by itself");
  the cost report closes it (Idle, "Done, unread", notification). Should none come, the turn
  closes after 60 s with nothing happening and no tool call running. A prompt sent meanwhile
  takes the turn over. A prompt's own turn ends as its result is read, so it is always told
  before what the agent does next.
- **TODO: show the background processes themselves.** claude-agent-acp tells their lifecycle
  only to clients of its AIR extension that declare the `asyncTasks` capability
  (`clientCapabilities._meta`, checked by `clientSupportsAirCapability`): `async_task_spawned`,
  `async_task_progress` and `async_task_state_update`. With it, a task could show
  "2 background processes" (with what each runs) while its agent is idle. First spike what else
  changes when Wrangler announces itself as an AIR client (about six places in the adapter check
  `isAirClient`), then record a session and build on it.

### 5.4 Attention
- IDE notification (balloon) and optional system notification when a task enters
  **Needs attention** or **Idle**, rate-limited, suppressed if that chat is focused.
- Status bar widget: `2 need attention · 3 working` (nothing when no task needs a look), click opens the tool window.

---

## 6. UI

### 6.1 Wrangler tool window — the task list
Docked on the **left** by default. A tree: folders and tasks. Each task row is just
**status indicator + task name + how long ago it updated**; everything else is in the
tooltip and the chat header, so the list stays scannable.

```
Wrangler                                  [+] [📁] [⧉ Open in IDE] [⚙]
▾ 📁 Billing
    🟠 ENG-123 Fix login redirect                 2m
    ◐  ENG-131 Add CSV export                     5m
    🔵 ENG-118 Refactor invoice totals           40m
▸ 📁 Spikes  ⚪ (1)
◐  Bump Gradle to 9.2                            just now
⚪ Flaky test in AuthServiceTest                  1h
```

- **Sort:** tasks are sorted most recently updated first (§5.2 defines "updated"),
  within each folder and in the ungrouped list. Task rows move as tasks update; folders
  don't (see below).

#### Folders — **decided**
- **One level.** Folders contain tasks only; no folders inside folders.
- **Manual order.** You drag folders to reorder them, and they stay where you put them.
  New folders go at the top. Keyboard equivalents: *Move Folder Up / Down*.
- **Ungrouped tasks appear below the folders**, sorted by recency.
- **Manual filing only.** Wrangler never moves a task between folders on its own. The New Task
  dialog's folder picker defaults to the last folder you used (or none), and a folder's
  context menu has *New Task in This Folder*.
- **Moving tasks:** drag and drop (multi-select supported), or *Move to Folder…* in the
  task context menu. Dropping a task on empty space at the bottom ungroups it.
- **Folder row:** name, plus the most urgent child's indicator and a task count when
  collapsed (`▸ 📁 Spikes ⚪ (1)`), so a collapsed folder still tells you if something
  needs you.
- **Rename / Delete folder:** deleting a folder never touches its tasks. They move to
  ungrouped, and the confirmation says how many.
- **Empty folders** stay visible, so a folder you just created doesn't disappear.
- **Filter interaction:** in the *Active* view, archived tasks are hidden but their folders
  stay; in *Archived*, only folders that contain archived tasks are shown.
- **Persistence:** folder list, order, and expanded/collapsed state are kept per project
  in `.idea/wrangler.xml` (§7). Folders are personal, not shared via `.wrangler.json`.
- **Tooltip:** branch, base, ticket link, plan progress (4/7), current activity, git
  summary (3 changed · ↑2 · base moved), task info reported by the setup script (§3.7).
- **Double-click / Enter:** open (or focus) the task's chat tab in the editor area.
- **Status details:** each task has a caret that shows or hides rows under it: what the
  agent is doing (current tool and the turn's elapsed time) or what it is waiting on (your
  approval, your reply, a failed agent or setup), plan progress, its last reply when it's
  waiting on you, the branch's git state (uncommitted, ahead/behind base) and warnings.
  Shown by default; Expand All / Collapse All in the toolbar. Rows update in place, so the
  working spinner animates smoothly.
- **Toolbar:** New Task, New Folder, Open in IDE, filter (Active / Archived / All),
  settings.
- **Context menu:** the lifecycle actions in §3.6, plus "Compare with base" (delegates to
  IntelliJ's compare, §1).
- Speed search by typing, as in any IntelliJ tree.
- A task running in the main checkout (§3.8) has a **"main"** badge on its row.

### 6.2 Chat view — **decided: editor tabs in the primary project**
Each task's chat is a custom `FileEditor` on a virtual file, opened in the **primary
project's editor area**. The tab title is the task name and the tab icon is the status
indicator. This gets splits, drag-to-new-window, and side-by-side chats for free from
the platform, and keeps the tool window a compact list.

Chat contents:
- Messages with Markdown rendering and code blocks (copy, open file at line). Your own
  messages stand out (accent bar and tint, "You", space above), so each turn starts visibly.
- Tool calls as collapsible cards: kind, target, status, duration, short result.
  File paths are links that open the file *in the worktree*.
- Live plan/todo panel pinned at the top.
- Permission prompts as inline cards with Allow once / Always / Deny.
- Prompt box: multi-line, history (*built:* ↑ on the first line recalls the chat's earlier
  messages, newest first, ↓ goes back towards what you were typing, as in Claude Code's
  terminal), `@file` mentions resolved against the worktree,
  interrupt button while working.
- Header: task name, ticket link, branch, status, task info (§3.7), model, tokens,
  **Open in IDE**, Open terminal.

### 6.3 Rendering technology — **proposed decision**

Options considered:

| Option | Pros | Cons |
|---|---|---|
| **Compose via Jewel** | Native IntelliJ look, follows theme changes; Jewel is part of the platform since 2025.1; has a Markdown renderer with IDE styling; lazy lists suit a long, streaming transcript of cards. | Younger APIs, some churn between platform versions; text selection across separate messages is limited. |
| Swing + Kotlin UI DSL | Most mature; full platform integration. | Streaming, variable-height rich cards in Swing are a lot of hand-rolled layout and repaint work. |
| JCEF (embedded Chromium) | Easiest rich HTML/Markdown; free text selection. | Doesn't look native, must restyle per theme, heavier memory per tab, not available in every environment, JS↔Kotlin bridge to maintain. |

**Decision: use a mix.**
- **Chat transcript → Compose/Jewel.** This is where Compose earns its keep.
- **Prompt box → Swing `EditorTextField`**, placed *below* the Compose panel in the same
  `FileEditor` (Swing layout on the outside, no Swing nested inside Compose). A real
  editor field gives us IntelliJ completion for `@file` mentions, undo, and standard
  keymaps for free.
- **Task list (tool window) → Swing** (`Tree`/`JBTable`). It is a standard list that needs
  IntelliJ's context-menu actions, speed search, and action `DataContext`, which Swing
  components get natively.

**Chat rendering architecture:**
```
event log (§4.3) ──reduce──▶ List<ChatItem> (StateFlow) ──▶ LazyColumn(key = item.id)
```
- `ChatItem` is a plain, UI-free model: `UserMsg`, `AssistantMsg(markdown, streaming)`,
  `ToolCard(kind, title, target, status, duration, summary)`, `PlanPanel`,
  `PermissionCard`, `SystemNote`. The reducer is pure Kotlin, so it is unit-testable and
  the UI tech can change later without touching agent code.
- Streaming deltas update one `AssistantMsg` in place; updates are throttled to ~30/s
  so fast streams don't re-lay-out the list on every token.
- Markdown via Jewel's Markdown renderer with IDE styling. Code blocks get a
  Copy button and "open in worktree" for fenced blocks that name a file; no embedded
  full editors per block (too heavy in long chats).
- File paths in messages and tool cards become links that open the file in the task's
  worktree (or in the worktree's window if it's open).
- Long sessions: completed tool cards collapse to one line, and only visible items are
  laid out (lazy list), so very long transcripts stay smooth.
- Selection: per-message `SelectionContainer`, plus "Copy message" and "Copy transcript
  as Markdown" actions as a workaround for the cross-message selection limitation.

**Consequences:**
- Platform baseline is **2026.2+** (§8), comfortably above what Compose/Jewel and ACP need.
- Gradle: IntelliJ Platform Gradle Plugin 2.x with the platform's bundled Compose/Jewel
  modules (not a separately shipped Compose runtime). The setup:
  - `build.gradle`: `composeUI()`, plus a `bundledModule` for each platform module used
    directly (`intellij.platform.jewel.markdown.core`, `.ideLafBridgeStyling`, the
    `extensions.gfmTables`/`gfmStrikethrough`/`autolink` Markdown extensions, and the VCS
    modules).
  - `plugin.xml`: `<depends>com.intellij.modules.compose</depends>`, and the same modules
    as `<module name="…"/>` entries under `<dependencies>`.
  - The two lists must match. Tests can't catch a missing `<module>` (their classpath is
    flat); the IDE fails at runtime with `NoClassDefFoundError`. `PackagingTest` checks it.
    The one exception is `intellij.json.backend` (the `.wrangler.json` schema), reached
    through the optional `com.intellij.modules.json` dependency in `wrangler-json.xml`
    (checked in `runIde` on 2026.2: the schema, completion and validation all work).
- Jewel APIs can change between platform versions; keep all Compose code under `ui/chat`
  so the rest of the plugin doesn't depend on it.

**Spike (alongside the §4.2.4 ACP spike):** render a recorded event log of ~2,000 items
with live streaming into it; check scroll smoothness, memory per open chat tab, theme
switching, and Markdown fidelity (tables, nested lists, code).

### 6.4 Opening a worktree in the IDE — **decided**
Worktrees are **never** attached to the primary project (that would mean duplicate
symbols, search noise, and indexing cost). Instead every task has an **Open in IDE**
button — tool window toolbar, context menu, and chat header — that:
1. Focuses the worktree's project window if it's already open.
2. Otherwise opens the worktree directory as a project in a **new window** (the
   platform's normal open-project path, so Gradle/Maven/npm import works as usual).
3. Makes the task's chat available in that window too. Tasks and agent sessions belong to
   the **repository**, not to a window: the main checkout's window and every worktree window
   of the repository share them, so the chat can be opened and continued from either, and
   an agent keeps running if the primary window closes. Agents stop when the last window
   of the repository closes (they resume on the next message).
4. In a worktree window the Wrangler tool window lists **only that worktree's task** — no
   folders, filters, or unmanaged-worktree list. If no task tracks the worktree yet, it is
   listed as unmanaged, and New Task preselects adopting it (§3.4).

From any window — typically the main checkout's — a task's worktree can also be looked at
without opening it (task menu and chat header):
- **Show Uncommitted Changes**: an editor tab laid out like a commit's changes — the
  worktree's staged, unstaged and untracked files as a tree, and the selected file's diff
  beside it (the right side is the live file, so it can be edited there). Refresh re-reads.
- **Show All Changes Since Base**: everything the task changed since its branch left the base
  branch — its commits plus uncommitted work — against the merge base.
- **Show Branch History**: a Git log tab filtered to the task's branch.

The repository is found by reading `.git` directly (a worktree's `.git` file → its
`commondir` → the main checkout), so no git process runs on the UI thread.

If a project wants freshly opened worktrees to be immediately runnable, its setup script
can copy `.idea/runConfigurations` or other IDE files (§3.7). The first open of a
worktree still indexes it; that cost is only paid for worktrees you actually open.

---

## 7. Persistence

- **Team config** (committed): `.wrangler.json` at repo root — branch template, base branch,
  setup/teardown script paths (§3.7).
- **Per repository** (app-level `wrangler.xml` in the IDE config, one entry per main checkout,
  not shared): tasks (id, name, slug, ticket, worktree path, branch, base ref, folder,
  agent id, session ids, archived flag, last-updated, last-read, task number, task info
  from setup, notes), folders, personal script overrides. Per repository rather than per
  project so worktree windows share them (§6.4). Earlier versions kept this in the
  project's `.idea/wrangler.xml`; it is migrated on first open.
- **App-level**: worktree root, agent CLI
  paths and arguments, Linear API key (in IntelliJ's password safe), notification prefs.
- **Event logs**: `<system cache>/wrangler/repo-<repo-hash>/sessions/<session-id>.jsonl`.

---

## 8. Architecture

```
ui/          tool window, chat FileEditor, status bar widget, dialogs, actions
tasks/       TaskService (project service): task model, folders, state store, reconciliation
tickets/     TicketResolver EP; Linear resolver (URL parsing, optional API)
git/         WorktreeService: git worktree ops, safe removal, status polling (git4idea + git CLI)
setup/       .wrangler.json model + schema, setup/teardown script runner, WRANGLER_OUTPUT parsing
agents/      AgentAdapter EP, session manager, event log, state machine
agents/acp/  ACP client (JSON-RPC over stdio)
agents/claude/  Claude Code adapter (ACP or native headless), observed mode (hooks/transcripts)
notify/      attention rules, notifications
```

- **Threading:** Kotlin coroutines on the service's injected `CoroutineScope`; no blocking
  on EDT; agent processes managed with `OSProcessHandler`/coroutine process wrappers.
- **State:** `TaskService` exposes `StateFlow<List<TaskView>>`; UI only observes.
- **Platform dependencies:** `Git4Idea`, `org.jetbrains.plugins.terminal`, Compose/Jewel
  bundled modules.
- **Build:** IntelliJ Platform Gradle Plugin 2.x (current project is a plain Kotlin JVM
  template and will be converted).
- **Target platform — decided:** **2026.2 and later, all JetBrains IDEs** that have Git and
  the terminal (IDEA, WebStorm, PyCharm, GoLand, …). `plugin.xml` depends only on
  `com.intellij.modules.platform`, `Git4Idea`, and the terminal plugin — never on
  Java/IDEA-only modules — so it installs everywhere. Build against IDEA; run the plugin
  verifier against a few other IDEs in CI.

---

## 9. Milestones

M1 is everything Air gets wrong (§1.1), before any agent work.

1. **M1 — Tasks and worktrees, no agents yet.** Plugin skeleton; New Task dialog with
   task-name/Linear-URL input and live branch/worktree preview; `.wrangler.json` with
   setup/teardown script hooks; safe removal with the uncommitted-work check;
   Open in IDE; tool window with status, recency sort, and folders; adopt existing
   worktrees.
2. **M2 — Managed Claude Code chat.** ACP client, event stream, state machine, chat
   editor tab with messages/tool calls/permissions, resume after restart; main-checkout tasks (§3.8) with document-routed edits.
3. **M3 — Progress and attention.** Plan/todo tracking, unread state, stalled detection,
   notifications, status bar widget. *Done.*
4. **M4 — Breadth.** Observed mode for hand-launched agents, more agents, more ticket
   resolvers (GitHub, Jira), bulk cleanup. *Done*, with moving between modes (§4.2.3).

---

## 10. Decision log

| # | Question | Decision | § |
|---|---|---|---|
| 1 | What Air gets wrong | Naming, unsafe deletion, no per-worktree setup, no Open in IDE | 1.1 |
| 1a | Worktree customization | Project-owned setup/teardown scripts named in `.wrangler.json`; Wrangler only calls them with task context. Uncommitted-work check stays in Wrangler. | 3.7 |
| 2 | Agents | Claude Code only in v1; plug-in point for others later | 4.2.1 |
| 3 | Agent protocol | ACP for chats Wrangler runs; hooks + transcripts for agents you start in a terminal | 4.2 |
| 3a | Hook event delivery | Per-task inbox directory (a file per event), not a localhost socket | 4.2.2 |
| 4 | Where chats live | Editor tabs in the primary project | 6.2 |
| 5 | Worktree location | `{repoParent}/{repoName}.wrangler/{slug}`, home-dir fallback; paths never move | 3.2 |
| 5a | Worktrees as content roots | Never; Open in IDE opens a new window | 6.4 |
| 6 | Chat UI tech | Compose/Jewel transcript; Swing prompt box and task list | 6.3 |
| 7 | Platform | 2026.2+, all JetBrains IDEs with Git + terminal | 8 |
| 8 | Agents per task | One running session at a time; earlier sessions kept as history | 2 |
| 9 | Branch template | `{user}/{slug}`, `{user}` from slugged `git config user.name` | 3.3 |
| 10 | Folders | One level, manual order, ungrouped below, manual filing only | 6.1 |
| 11 | Ticket URL to agent | Yes by default, in the first prompt; per-project setting to turn off | 3.1 |
| 12 | Tasks in the main checkout | Allowed, one per repository at a time; current branch by default; no setup/teardown; finishing never touches files | 3.8 |

### Still to verify (spikes, not decisions)
- Transcript performance with ~2,000 items and live streaming (§6.3 spike).
