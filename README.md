# Fart

An IntelliJ plugin for running parallel coding agents, one per git worktree. Each task gets its own
worktree and branch, and a chat with an agent (Claude Code over ACP) that you can open from the main
project window or from the worktree's own window. See [docs/DESIGN.md](docs/DESIGN.md) for the design.

## Requirements

- **JDK 25.** The 2026.2 platform is compiled for Java 25. Gradle picks it up through the Kotlin
  toolchain (`jvmToolchain(25)`), so any installed JDK 25 works.
- **git** on your `PATH`. The plugin and the integration tests run the git CLI.
- **Node.js / `npx`** on your login-shell `PATH`, only for chatting with an agent. Fart launches
  `@agentclientprotocol/claude-agent-acp` through `npx` and uses your Claude login.

Everything else, including the Gradle wrapper and the IntelliJ IDEA 2026.2.5 SDK, is downloaded on
the first build. The plugin targets IntelliJ 2026.2 and later.

## Build

```sh
./gradlew buildPlugin
```

This produces `build/distributions/fart-<version>.zip`.

To install it without the Marketplace, go to **Settings → Plugins → ⚙ → Install Plugin from Disk…**,
pick the zip (not the jar inside it), and restart the IDE. To update, rebuild and install the new zip
the same way.

## Configure

Fart has two places for configuration:

- **IDE settings** (Settings → Tools → Fart): your own preferences, for every project.
- **`.fart.json`** at the repository root: the team's conventions for worktrees and branches,
  committed with the code.

### IDE settings

| Setting | What it does |
|---|---|
| **Default mode** | The permission mode new chats start in: Manual, Accept edits, Plan, Auto (the default), Bypass permissions, or Agent's default. Each chat can pick its own mode in its header, and that choice wins. |
| **Claude in Chrome** | Whether agents get the Claude in Chrome browser tools, as `claude --chrome` does in a terminal. The default follows Claude Code's own "Enabled by default" setting (`claudeInChromeDefaultEnabled` in `~/.claude.json`); you can also pick Always on or Off. Needs the Chrome extension, and applies to agents started after the change. |

The model and effort level are chosen per chat, in the chat header. Fart remembers each chat's choice.

**Agents.** Claude Code is built in and uses your existing Claude Code login, so there is nothing to
configure. Fart also lists the agents in `~/.jetbrains/acp.json`, the file JetBrains AI Assistant
uses, so an agent you've set up there shows up in the New Task dialog's Agent list.

### Worktrees

**Where they go.** Each task's worktree is created next to the main checkout, in a sibling
directory named after the repository:

```
~/projects/
  myrepo/                  ← main checkout (the project you open)
  myrepo.fart/
    fix-login-redirect/    ← one directory per task, named after the task
```

If the repository's parent directory isn't writable, worktrees go under
`~/.fart/worktrees/<repo>-<hash>/` instead. To put a task's worktree somewhere else, edit the
**Worktree** field in the New Task dialog. A worktree never moves once created, because agents key
their saved sessions on its path. Renaming a task doesn't rename its directory.

**Existing worktrees.** To use a worktree you made yourself, choose **Existing worktree** in the New
Task dialog, or right-click it under **Unmanaged worktrees** in the task list and choose **Adopt Worktree**.
Fart leaves it where it is. If a setup script is configured, either way offers to run it (off by default,
since the worktree may already be set up).

**Branches and base branch.** Set these in `.fart.json` (below), or per task in the New Task dialog:

- `branchTemplate` names each task's branch. The default is `{user}/{slug}`, for example
  `jane-doe/eng-123-fix-login-redirect`. The tokens are:
  - `{slug}`: the task's slug
  - `{ticketId}`: the ticket ID, lowercased
  - `{title}`: the task title without the ticket ID
  - `{user}`: your git `user.name`, slugged
- `baseBranch` is what new branches start from. If it isn't set, Fart uses the repository's default
  branch (from `origin/HEAD`, then `main`, then `master`).

**Setup and teardown scripts.** Fart doesn't assume anything about what a worktree needs. Copying
`.env`, choosing a unique port, creating a database or installing dependencies is up to your
project's own scripts, which Fart runs at the right time:

```jsonc
// .fart.json (comments and trailing commas are allowed)
{
  "branchTemplate": "{user}/{slug}",
  "baseBranch": "main",
  "worktree": {
    "setup":    "scripts/fart/setup.sh",                  // after the worktree is created, before the agent starts
    "teardown": ["bash", "scripts/fart/teardown.sh"]      // when the task is removed, before the worktree is deleted
  }
}
```

- **The command.** Each script is a path to an executable or an argv array. Fart runs it directly,
  not through a shell, so it behaves the same on every OS. To use a shell, write the array
  `["bash", "..."]`. Paths resolve against the main checkout, so the current version of the script
  always runs. Fart reads `.fart.json` from the main checkout too, so whatever branch is checked out there
  must contain both `.fart.json` and the scripts. Switching to a branch without them turns setup off. Both entries are optional. IntelliJ offers completion and validation while you edit
  `.fart.json`.
- **Where and with what.** A script runs in the task's worktree with these environment variables:

  | Variable | Example |
  |---|---|
  | `FART_EVENT` | `setup` or `teardown` |
  | `FART_TASK_ID`, `FART_TASK_NAME`, `FART_TASK_SLUG` | `t_7f3a9c`, `ENG-123 Fix login redirect`, `eng-123-fix-login-redirect` |
  | `FART_TASK_NUMBER` | `1`, `2`, …: unique among the repository's live tasks, stable for the task's life. Handy for per-task ports or database names. |
  | `FART_BRANCH`, `FART_BASE_BRANCH` | `jane-doe/eng-123-fix-login-redirect`, `main` |
  | `FART_WORKTREE`, `FART_MAIN_CHECKOUT` | absolute paths. The main checkout is where to copy gitignored files such as `.env` from. |
  | `FART_TICKET_ID`, `FART_TICKET_URL` | `ENG-123`, the ticket link. Empty for plain-text tasks. |
  | `FART_OUTPUT` | a file the script may write `KEY=VALUE` lines to |

- **Passing values to teardown.** Lines the setup script writes to `$FART_OUTPUT` (keys
  `[A-Z0-9_]`, single-line values) are saved with the task. They're passed to teardown as
  `FART_INFO_<KEY>`. For example, setup writes `PORT=3002` and teardown reads `$FART_INFO_PORT`.
- **Exit code.** `0` means success. If setup fails, the worktree is kept and the agent isn't started:
  use **Show Setup Log** and **Retry Setup** in the task's menu, or send a message to start the agent
  anyway. If teardown fails, removal stops, and you can retry it, remove without it, or cancel.
- **When they rerun.** Write setup so it can safely run twice (Retry Setup reruns it), and teardown so
  it copes with a half-set-up worktree.
- **Logs.** Output is saved to the task's setup and teardown logs.
- **Safety.** Scripts run only in trusted projects, and Fart asks before running a script command it
  hasn't run before (and again if the command changes). Teardown runs only for worktrees whose
  setup ran under Fart.

**Removing a task.** Fart checks for uncommitted work first. If there is any, you can:

- commit it as a WIP commit on the branch and remove the worktree
- open the worktree to look at it
- discard the changes and remove it, after a second confirmation that lists the files

The branch is kept unless you choose to delete it, which Fart offers only when it's fully merged
into its base branch.

See [docs/DESIGN.md](docs/DESIGN.md) §3 for the full rules.

## Test

```sh
./gradlew test
```

The tests run headlessly on the IntelliJ test framework (JUnit 4):

| Tests | What they cover |
|---|---|
| `NamingTest`, `ParsersTest` | Pure logic: slugs, branch templates, git output parsing, default-branch rules, task-tree scoping, state serialization |
| `GitIntegrationTest` | Real `git` in a temp directory: worktrees, branch checks, safe removal, repository location |
| `NewTaskDialogTest`, `ChatEditorTest` | The real Swing dialog and Compose chat editor, built headlessly |
| `ChatModeTest` | Chat permission modes: the Settings default, per-chat choices, re-applying them to new sessions (with a fake agent) |
| `AgentsTest`, `AcpReplayTest` | Agent protocol handling, replaying recorded ACP sessions from `src/test/resources/acp/` |
| `LiveAgentTest` | The real Claude Code agent. **Skipped by default** (see below) |

Run a single class or method:

```sh
./gradlew test --tests dev.fart.GitIntegrationTest
./gradlew test --tests 'dev.fart.NewTaskDialogTest.testAdoptsExistingWorktree'
```

Reports are written to `build/reports/tests/test/index.html`.

### Live agent test

`LiveAgentTest` talks to the real agent, using your Claude login and a few tokens. It needs `npx`.

```sh
./gradlew test --tests dev.fart.LiveAgentTest -Dfart.liveAgent=true
```

### Plugin verification

Unit tests use a flat classpath, so they can't catch a class the plugin uses without declaring its
module in `plugin.xml`. That kind of mistake only shows up as a crash in a real IDE. Run the
platform's verifier before releasing:

```sh
./gradlew verifyPlugin
```

## Run in a sandbox IDE

```sh
./gradlew runIde
```

This starts IntelliJ IDEA with the plugin installed, using a separate sandbox under
`.intellijPlatform/sandbox/`, so your own IDE settings and tasks aren't touched. The sandbox heap is
capped at 2 GB.

For a quick smoke check, add `-Dfart.debug.openFirstChat=true`. Each window then logs what Fart sees
and opens its task's chat, and the main window also runs **Open in IDE** on the first task. Look for
`FART-DEBUG` lines in `.intellijPlatform/sandbox/fart/IU-2026.2.5/log_runIde/idea.log`.

## Troubleshooting

- **Memory.** The build is set up to run one Gradle daemon with a 2 GB heap, compiling Kotlin
  in-process (`gradle.properties`). Run `./gradlew --stop` when you're done to free it, especially
  with the sandbox IDE or your own IDE running.
- **`NoSuchMethodError` in tests after changing a constructor or signature.** Incremental compilation
  occasionally keeps stale test classes. Delete them and rerun:
  `rm -rf build/classes/kotlin/test build/kotlin/compileTestKotlin && ./gradlew test`.
  The Gradle build cache is disabled for the same reason.
