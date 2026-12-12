# demo-robot

Runs the Marketplace demo take (wrangler-demo's `RECORDING.md`) in a sandbox IDE, so you can record it without
having to click on cue. It creates the tasks, types the prompts, switches modes, waits for the states each shot
needs, approves #3, lays out the side-by-side chats and cleans up. It prints a timestamp at every still (📷).

It works from inside the IDE, through the robot server plugin's JavaScript bridge. It never sends macOS mouse or
keyboard events, so:

- it needs no Accessibility or Screen Recording permission
- the pointer never moves on camera
- you can keep using your mouse while it runs.

The chat transcript is Compose, which the robot's component tree can't see. The driver reads it, and presses its
buttons such as **Yes** on a permission card, through the transcript's accessibility tree.

It's a separate Gradle build. The plugin's build never sees its dependencies, and it isn't part of the plugin.

## One-time setup

1. **Start the sandbox IDE** (from the plugin repository; leave it running):

   ```
   ./gradlew runIdeForUiTests
   ```

   It's IntelliJ IDEA with this branch's Wrangler and the robot server, listening on `127.0.0.1:8580`. It opens
   `~/projects/wrangler-demo` (or `DEMO_REPO`) straight away. Its settings persist in `.intellijPlatform/sandbox/`,
   separate from `runIde`'s. Quitting it, or closing its last window, ends the Gradle command; start it again the
   same way. It remembers the setup below (demo project open, Wrangler showing, **Stalled after** = 1), so after a
   restart you can go straight to [A take](#a-take). If the project doesn't open, run `setup` again.

2. **Close `wrangler-demo` in your normal IDE.** Both IDEs would see the same worktrees.

3. **Let the driver set the sandbox up:**

   ```
   ./gradlew -p demo-robot -q run --args=setup
   ```

   This opens `~/projects/wrangler-demo` (set `DEMO_REPO` to change it), shows Wrangler, sets **Stalled after** to
   1 minute and goes full screen.

4. **By hand, once, in the sandbox IDE:**
   - default theme and editor font 14–15
   - sign in to your JetBrains account (**Help → Register…**), or the toolbar shows **Unlock Ultimate**
   - close the tool windows you won't show
   - start one task by hand with **Agent: Claude Code** and **Allow** its setup script; then remove it and **Allow**
     teardown. That way the sandbox remembers the agent and both scripts, and the take doesn't stop on *Run Project
     Script?*

   Claude Code's sign-in, `gh` and the folder's trust are shared with your normal setup.

5. **Check it works** with a throwaway task. This costs one tiny agent turn:

   ```
   ./gradlew -p demo-robot -q run --args=probe
   ```

   It runs the task through every step and should end with `✓ Probe passed`.

## A take

```
./gradlew -p demo-robot -q run --args=check     # what isn't ready (leftover tasks, worktrees, local or GitHub branches, ports)
./gradlew -p demo-robot -q run --args=take      # waits for Enter: start recording first
```

`check` lists anything in the way. Tasks you made on `wrangler-demo` in your normal IDE count too: remove them there,
then close `wrangler-demo` in that IDE.

`take` runs `check` again, then waits. Start your screen recorder, then press Enter. From then on it prints
timestamps, with a 📷 line at each still.

If a scene goes wrong, stop the take with Ctrl+C and pick up from there: `take 7` runs from scene 7 to the end,
`take 7 9` runs scenes 7 to 9, and `scene 8` runs only scene 8. `scenes` lists them. Scene 12 (an agent in the terminal) is left out: do it by hand if you want it.

The log's times start when you press Enter. Copy the 📷 lines into `RECORDING.md`'s timestamp log.

The agents are as unpredictable as ever. The driver waits for each state rather than guessing:
- **Scene 6** starts #4 only once #1 is done.
- **Scene 7** waits for #4 to show Stalled, then says whether every task is in its planned state. If one isn't, the
  states have moved on and the hero still is off plan: run `scene 7` again on a later take.

## Afterwards

Reset before the next take:

```
./gradlew -p demo-robot -q run --args=reset
```

It asks first, then:
- stops any agent still working
- removes every task, discarding uncommitted work
- resets the demo repository's `main` to `origin/main`
- deletes every branch but `main`, both local and on GitHub (agents sometimes push theirs). A branch left on
  GitHub makes New Task warn that the branch already exists, which spoils the S2 still
- runs `check`

The reset matters: scene 11 merges #1's fix into `main` locally. If that merge stays, the next take's #1 finds its issue
already fixed and commits nothing, and Clean Up Merged then has nothing to offer. `check` refuses to start a take
in that state.

Reopen any issues the agents closed (they shouldn't: nothing is pushed).

## Other commands

| Command | |
|---|---|
| `status` | each task's status |
| `transcript <task>` | a chat's transcript as the driver sees it (task: issue number or name) |
| `shot <file.png>` | the sandbox window as drawn, at half size, whatever Space it's on |
| `files <path>...` | show demo repository files side by side (tests the layout) |
| `scrollto <task> [label]` | expand a chat's newest card naming `label` (default: the smoke test) and scroll it to the top |
| `subagents <task>` | how many tool calls each of a task's sub-agents has made, from Wrangler's chat model |
| `width [fraction]` | the Wrangler tool window's width, or set it (`0.22` = 22% of the window) |
| `texts` | every visible text in the IDE |
| `js <file.js>` | run a script's body in the IDE, with the driver's helpers, and print what it returns |

`http://127.0.0.1:8580` in a browser shows the IDE's live component tree, for finding XPaths.

## Writing scenes

The scenes are in `src/main/kotlin/demo/Take.kt`, built from `Wrangler.kt`:

| Method | Does |
|---|---|
| `newTask`, `waitForSetup` | start a task |
| `setMode`, `send` | set up and prompt its chat |
| `status`, `transcript` | read its state |
| `pressInChat`, `taskAction`, `toolbarAction` | press things |
| `sideBySide`, `setWranglerWidth` | lay out the editor area and the task list |
| `scrollChatTo` | bring a transcript card to the top of its chat |
| `waitUntil` | wait for a condition |

Gotchas, all handled in `Robot.kt` and `Wrangler.kt`:

- **The IDE's scripting is Rhino (old JavaScript).** Use `var`: `const` and `let` break in recursive functions.
  `instanceof` doesn't work across the IDE's class loaders, so test for a method instead.
- **Wrangler's classes** come from its plugin class loader (`cls(...)` in the prelude), not from `importClass`.
- **Button presses that open or answer dialogs** must be scheduled with `ModalityState.any()`. A plain `invokeLater`
  waits until every dialog closes.
- **Gradle's `--args`** strips quotes. That's why XPaths and scripts live in code, not on the command line.
