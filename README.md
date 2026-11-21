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
