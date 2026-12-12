# Wrangler

[![Build](https://github.com/mlehmoine/wrangler/actions/workflows/build.yml/badge.svg)](https://github.com/mlehmoine/wrangler/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

<!-- Plugin description -->
Wrangler runs coding agents in parallel inside your JetBrains IDE, each in its own git worktree.

- **One task, one worktree.** Each task gets its own branch and worktree, so agents never step on each
  other or on your own checkout. Wrangler creates the worktree, runs your project's setup script, and
  cleans up when you're done, without losing uncommitted work.
- **A chat for each task.** Chat with the task's agent in an editor tab. Tool calls, plans, file edits
  and permission requests show inline, and you can open the chat from the main window or from the
  worktree's own window.
- **See every agent at a glance.** The task list shows which agents are working, waiting for you, or
  done, with what changed on each branch.
- **Any ACP agent.** Claude Code is built in, using your existing Claude login. Add other agents from the
  ACP Registry, or any agent that speaks the Agent Client Protocol.
- **Fits your project.** Name branches from a template, start from your team's base branch, and copy
  `.env` files or pick ports with your own setup and teardown scripts, configured in `.wrangler.json`.

Needs git. Claude Code and other npm-based agents also need Node.js.

[Source code](https://github.com/mlehmoine/wrangler) · [Report an issue](https://github.com/mlehmoine/wrangler/issues)
<!-- Plugin description end -->

Source, issues and docs: [github.com/mlehmoine/wrangler](https://github.com/mlehmoine/wrangler).
See [docs/DESIGN.md](docs/DESIGN.md) for the design.

## Install

In the IDE: **Settings → Plugins → Marketplace**, search for **Wrangler**, and install it. Wrangler
works in IntelliJ IDEA and the other JetBrains IDEs, 2026.2 and later.

## Requirements

- **JDK 25.** The 2026.2 platform is compiled for Java 25. Gradle picks it up through the Kotlin
  toolchain (`jvmToolchain(25)`), so any installed JDK 25 works.
- **git** on your `PATH`. The plugin and the integration tests run the git CLI.
- **Node.js / `npx`** on your login-shell `PATH`, for Claude Code and other npm-based agents. Wrangler
  launches `@agentclientprotocol/claude-agent-acp` through `npx` and uses your Claude login. Agents
  from the ACP Registry may need `npx` or `uvx`, or nothing (binaries are downloaded).

Everything else, including the Gradle wrapper and the IntelliJ IDEA 2026.2.5 SDK, is downloaded on
the first build. The plugin targets IntelliJ 2026.2 and later.

## Build from source

```sh
./gradlew buildPlugin
```

This produces `build/distributions/wrangler-<version>.zip`.

To install it without the Marketplace, go to **Settings → Plugins → ⚙ → Install Plugin from Disk…**,
pick the zip (not the jar inside it), and restart the IDE. To update, rebuild and install the new zip
the same way.

## Moving from Fart

Wrangler was called Fart. The first time Wrangler starts, it copies Fart's tasks, settings, chat
histories and setup logs, and tells you how many tasks it brought across. It leaves Fart's own files as
they are. Then disable or uninstall the Fart plugin, since both would manage the same worktrees.

- **Worktrees don't move.** Existing tasks keep their worktrees in `<repo>.fart/`, because agents key their
  saved chats on the path. New tasks go to `<repo>.wrangler/`.
- **`.fart.json` still works.** Wrangler reads `.wrangler.json`, and falls back to `.fart.json`. With
  `.fart.json`, scripts get every variable under both names (`WRANGLER_TASK_NUMBER` and
  `FART_TASK_NUMBER`), so existing scripts keep working. To finish moving, rename the file to
  `.wrangler.json` and change your scripts to the `WRANGLER_` names.

## Configure

Wrangler has two places for configuration:

- **IDE settings** (Settings → Tools → Wrangler): your own preferences, for every project.
- **`.wrangler.json`** at the repository root: the team's conventions for worktrees and branches,
  committed with the code.

### IDE settings

| Setting | What it does |
|---|---|
| **Default mode** | The permission mode new chats start in: Manual, Accept edits, Plan, Auto (the default), Bypass permissions, or Agent's default. Each chat can pick its own mode in its header, and that choice wins. |
| **Claude in Chrome** | Whether agents get the Claude in Chrome browser tools, as `claude --chrome` does in a terminal. The default follows Claude Code's own "Enabled by default" setting (`claudeInChromeDefaultEnabled` in `~/.claude.json`); you can also pick Always on or Off. Needs the Chrome extension, and applies to agents started after the change. |

The model and effort level are chosen per chat, in the chat header. Wrangler remembers each chat's choice.

### Agents

Each task chats with one coding agent, chosen in the New Task dialog or the chat header. Wrangler talks
to agents over the [Agent Client Protocol](https://agentclientprotocol.com) (ACP), so any ACP agent
works. Manage them in **Settings → Tools → Wrangler → Agents**:

- **Claude Code** is built in. It uses your existing Claude Code login, so there's nothing to configure.
- **From the ACP Registry.** Click **+ → From ACP Registry…** to add agents from the
  [ACP Registry](https://agentclientprotocol.com/registry), such as Gemini CLI, Codex, GitHub Copilot,
  OpenCode or goose. Wrangler runs the version the registry currently lists. Agents shipped as
  binaries are downloaded the first time each version runs, and checked against the registry's
  checksum when it has one. npm and Python agents run through `npx` (Node.js) or `uvx` (uv), which must
  be on your shell `PATH`.
- **Custom command.** Click **+ → Custom Command…** for any other ACP agent: give it a name, the command,
  arguments and environment variables (an API key, for example).
- **`~/.jetbrains/acp.json`.** Agents you set up for JetBrains AI Assistant are listed too.

**Signing in.** If an agent needs you to sign in, Wrangler asks how, using the options the agent offers.
Some agents sign in themselves, often in your browser. Others run their login in an IDE terminal, or need
an environment variable such as an API key. For those last two, finish the sign-in, then send your
message again.

The chat header shows the modes, models and effort levels the agent offers. Before an agent's first
chat, Wrangler doesn't know them yet, so the menus fill in once it starts.

### Worktrees

**Where they go.** Each task's worktree is created next to the main checkout, in a sibling
directory named after the repository:

```
~/projects/
  myrepo/                  ← main checkout (the project you open)
  myrepo.wrangler/
    fix-login-redirect/    ← one directory per task, named after the task
```

If the repository's parent directory isn't writable, worktrees go under
`~/.wrangler/worktrees/<repo>-<hash>/` instead. To put a task's worktree somewhere else, edit the
**Worktree** field in the New Task dialog. A worktree never moves once created, because agents key
their saved sessions on its path. Renaming a task doesn't rename its directory.

**Existing worktrees.** To use a worktree you made yourself, choose **Existing worktree** in the New
Task dialog, or right-click it under **Unmanaged worktrees** in the task list and choose **Adopt Worktree**.
Wrangler leaves it where it is. If a setup script is configured, either way offers to run it (off by default,
since the worktree may already be set up).

**Branches and base branch.** Set these in `.wrangler.json` (below), or per task in the New Task dialog:

- `branchTemplate` names each task's branch. The default is `{user}/{slug}`, for example
  `jane-doe/eng-123-fix-login-redirect`. The tokens are:
  - `{slug}`: the task's slug
  - `{ticketId}`: the ticket ID, lowercased
  - `{title}`: the task title without the ticket ID
  - `{user}`: your git `user.name`, slugged
- `baseBranch` is what new branches start from. If it isn't set, Wrangler uses the repository's default
  branch (from `origin/HEAD`, then `main`, then `master`).

**Setup and teardown scripts.** Wrangler doesn't assume anything about what a worktree needs. Copying
`.env`, choosing a unique port, creating a database or installing dependencies is up to your
project's own scripts, which Wrangler runs at the right time:

```jsonc
// .wrangler.json (comments and trailing commas are allowed)
{
  "branchTemplate": "{user}/{slug}",
  "baseBranch": "main",
  "worktree": {
    "setup":    "scripts/wrangler/setup.sh",                  // after the worktree is created, before the agent starts
    "teardown": ["bash", "scripts/wrangler/teardown.sh"]      // when the task is removed, before the worktree is deleted
  }
}
```

- **The command.** Each script is a path to an executable or an argv array. Wrangler runs it directly,
  not through a shell, so it behaves the same on every OS. To use a shell, write the array
  `["bash", "..."]`. Paths resolve against the main checkout, so the current version of the script
  always runs. Wrangler reads `.wrangler.json` from the main checkout too, so whatever branch is checked out there
  must contain both `.wrangler.json` and the scripts. Switching to a branch without them turns setup off. Both entries are optional. IntelliJ offers completion and validation while you edit
  `.wrangler.json`.
- **Where and with what.** A script runs in the task's worktree with these environment variables:

  | Variable | Example |
  |---|---|
  | `WRANGLER_EVENT` | `setup` or `teardown` |
  | `WRANGLER_TASK_ID`, `WRANGLER_TASK_NAME`, `WRANGLER_TASK_SLUG` | `t_7f3a9c`, `ENG-123 Fix login redirect`, `eng-123-fix-login-redirect` |
  | `WRANGLER_TASK_NUMBER` | `1`, `2`, …: unique among the repository's live tasks, stable for the task's life. Handy for per-task ports or database names. |
  | `WRANGLER_BRANCH`, `WRANGLER_BASE_BRANCH` | `jane-doe/eng-123-fix-login-redirect`, `main` |
  | `WRANGLER_WORKTREE`, `WRANGLER_MAIN_CHECKOUT` | absolute paths. The main checkout is where to copy gitignored files such as `.env` from. |
  | `WRANGLER_TICKET_ID`, `WRANGLER_TICKET_URL` | `ENG-123`, the ticket link. Empty for plain-text tasks. |
  | `WRANGLER_OUTPUT` | a file the script may write `KEY=VALUE` lines to |

- **Passing values to teardown.** Lines the setup script writes to `$WRANGLER_OUTPUT` (keys
  `[A-Z0-9_]`, single-line values) are saved with the task. They're passed to teardown as
  `WRANGLER_INFO_<KEY>`. For example, setup writes `PORT=3002` and teardown reads `$WRANGLER_INFO_PORT`.
- **Exit code.** `0` means success. If setup fails, the worktree is kept and the agent isn't started:
  use **Show Setup Log** and **Retry Setup** in the task's menu, or send a message to start the agent
  anyway. If teardown fails, removal stops, and you can retry it, remove without it, or cancel.
- **When they rerun.** Write setup so it can safely run twice (Retry Setup reruns it), and teardown so
  it copes with a half-set-up worktree.
- **Logs.** Output is saved to the task's setup and teardown logs.
- **Safety.** Scripts run only in trusted projects, and Wrangler asks before running a script command it
  hasn't run before (and again if the command changes). Teardown runs only for worktrees whose
  setup ran under Wrangler.

**Removing a task.** Wrangler checks for uncommitted work first. If there is any, you can:

- commit it as a WIP commit on the branch and remove the worktree
- open the worktree to look at it
- discard the changes and remove it, after a second confirmation that lists the files

The branch is kept unless you choose to delete it, which Wrangler offers only when it's fully merged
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
| `AgentRegistryTest` | ACP Registry agents: the registry format, downloads and checksums, signing in |
| `FartImportTest` | Moving from Fart: importing its tasks, `.fart.json`, `FART_*` variables |
| `LiveAgentTest` | The real Claude Code agent. **Skipped by default** (see below) |

Run a single class or method:

```sh
./gradlew test --tests io.github.mlehmoine.wrangler.GitIntegrationTest
./gradlew test --tests 'io.github.mlehmoine.wrangler.NewTaskDialogTest.testAdoptsExistingWorktree'
```

Reports are written to `build/reports/tests/test/index.html`.

### Coverage

IntelliJ's **Run with Coverage** reports 0% for these tests. It measures with JaCoCo, which skips
classes the platform's class loaders define without a code source, and those include all of
Wrangler's. Use Kover instead, which measures with IntelliJ's own coverage agent:

```sh
./gradlew test koverHtmlReport      # build/reports/kover/html/index.html
./gradlew test koverBinaryReport    # build/reports/kover/report.ic
```

To see coverage in the editor, open `report.ic` with **Run | Show Coverage Data…**, then **+**.

### Live agent test

`LiveAgentTest` talks to the real agent, using your Claude login and a few tokens. It needs `npx`.

```sh
./gradlew test --tests io.github.mlehmoine.wrangler.LiveAgentTest -Dwrangler.liveAgent=true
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

For a quick smoke check, add `-Dwrangler.debug.openFirstChat=true`. Each window then logs what Wrangler sees
and opens its task's chat, and the main window also runs **Open in IDE** on the first task. Look for
`WRANGLER-DEBUG` lines in `.intellijPlatform/sandbox/wrangler/IU-2026.2.5/log_runIde/idea.log`.

## Releasing

Releases are published from GitHub Actions when you push a tag `v<version>`
(`.github/workflows/release.yml`). Every push and pull request is built, tested and checked with the
Plugin Verifier (`.github/workflows/build.yml`).

**One-time setup**

1. **Signing certificate.** The Marketplace requires signed plugins. Create a key and a self-signed
   certificate, and keep them somewhere safe (a password manager), never in the repository:

   ```sh
   openssl genpkey -aes-256-cbc -algorithm RSA -out private_encrypted.pem -pkeyopt rsa_keygen_bits:4096
   openssl req -key private_encrypted.pem -new -x509 -days 3650 -out chain.crt
   ```

2. **Marketplace token.** Sign in to [plugins.jetbrains.com](https://plugins.jetbrains.com), then go to
   your profile → **My Tokens** and generate a token.
3. **GitHub secrets.** In the repository's **Settings → Secrets and variables → Actions**, add:

   | Secret | Value |
   |---|---|
   | `CERTIFICATE_CHAIN` | the contents of `chain.crt` |
   | `PRIVATE_KEY` | the contents of `private_encrypted.pem` |
   | `PRIVATE_KEY_PASSWORD` | the key's password |
   | `PUBLISH_TOKEN` | the Marketplace token; add it after step 4 |

4. **First upload by hand.** The Marketplace only accepts automated uploads for a plugin that already
   exists, so the release workflow skips the upload while `PUBLISH_TOKEN` is unset. Release the first
   version as below, download `wrangler-<version>-signed.zip` from its GitHub release, and upload it at
   **Upload plugin**. Pick the license (Apache-2.0) and the source URL there. JetBrains reviews the
   first version before it's public. Then add `PUBLISH_TOKEN`.

**Each release**

The quick way: in the repository's **Actions** tab, pick **Bump version**, then **Run workflow** on `main`.
Choose **patch**, **minor** or **major**, or type an exact version such as `0.3.0-beta.1`. It sets
`pluginVersion`, moves `CHANGELOG.md`'s Unreleased section under the new version, commits that to `main`,
tags it, and runs the release below. It stops first if the Unreleased section is empty or the tag already
exists. From a terminal: `gh workflow run bump-version.yml -f bump=minor`.

By hand:

1. Set `pluginVersion` in `gradle.properties`, for example `0.2.0`. A version with a suffix, such as
   `0.2.0-beta.1`, goes to the Marketplace's `beta` channel and becomes a GitHub pre-release.
2. In `CHANGELOG.md`, rename `## [Unreleased]` to `## [0.2.0]` and add a new empty `## [Unreleased]`
   above it. That section becomes the release notes in the Marketplace and on GitHub.
3. Commit, then tag and push:

   ```sh
   git tag v0.2.0 && git push origin main v0.2.0
   ```

The workflow checks that the tag matches `pluginVersion`, runs the tests, signs and uploads the
plugin, and creates the GitHub release with the zip. Marketplace updates appear after JetBrains'
review, usually within a couple of business days.

## Troubleshooting

- **Memory.** The build is set up to run one Gradle daemon with a 2 GB heap, compiling Kotlin
  in-process (`gradle.properties`). Run `./gradlew --stop` when you're done to free it, especially
  with the sandbox IDE or your own IDE running.
- **`NoSuchMethodError` in tests after changing a constructor or signature.** Incremental compilation
  occasionally keeps stale test classes. Delete them and rerun:
  `rm -rf build/classes/kotlin/test build/kotlin/compileTestKotlin && ./gradlew test`.
  The Gradle build cache is disabled for the same reason.
