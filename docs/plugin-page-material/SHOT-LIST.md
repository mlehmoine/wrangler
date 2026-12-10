# Marketplace media: shot list

What the plugin page needs, and where each piece comes from. The scenes are in the demo
repository's `RECORDING.md` (github.com/mlehmoine/wrangler-demo). `demo-robot` runs them and logs
the time of every 📷.

All stills are **1920 × 1080** (16:9). Export frames at 3840 × 2160, then scale down. Keep each
full-size original beside its `-1920` copy.

## Stills

In Marketplace order:

| # | Still | Scene | Caption | File | Status |
|---|---|---|---|---|---|
| 1 | **S1 hero** | 7 | Run several AI agents at once, each in its own worktree | `hero-2-1920.jpg` | ✅ Done |
| 2 | **S8 side by side** | 8 | Agents run and test the app in parallel: each worktree gets its own port and `.env` | `s8-side-by-side-1920.jpg` | ✅ Done |
| 3 | **S2 New Task** | 2.1 | Start a task from an issue | `s2-new-task-1920.jpg` | ✅ Done |
| 4 | **S6 sub-agents** (or a chat with plan and tool calls) | 4 | See exactly what each agent is doing | | ⬜ To do |
| 5 | **S5 needs attention** | 5 | Know when a task needs you | | ⬜ To do |
| 6 | **S4a changes** | 9.2 | Review the work | | ⬜ To do |
| 7 | **S7 your scripts** | 10 | Your scripts, your rules: ports, `.env` files, databases, dependencies | | ⬜ To do |
| 8 | **S9 clean up** (optional) | 11.2 | Clean up merged tasks | | ⬜ To do |

Extras, not on the Marketplace page: **S7a setup card** (scene 2.2), **S4b branch history**
(scene 9.3), **S10 terminal agent** (scene 12, which the robot doesn't run).

### What each still must show

- **S1 hero:** the task list wide, with one chat beside it. These states must be visible:
  - Done, unread
  - Working (at least one)
  - Needs attention (#3)
  - Stalled (#4)

  The status bar must read like `1 needs attention · 1 stalled · 1 done · 1 working`. No
  notification balloon, and no half-typed text in the message box. (`hero-2.jpg` had
  "Smoke-test that aga" typed; the `-1920` copy replaces it with the empty-box hint from
  `hero-1.jpg`.)
- **S8 side by side:** the chats for #1, #2 and #5 split three ways. Each shows its smoke-test
  card, `▸ Pantry on http://localhost:8081`, `:8082` and `:8083`, with green `✓ GET … → 200`
  lines. No notifications covering the chats.
- **S2 New Task:** the dialog after pasting the issue URL. Name and Branch are filled in
  (`wrangler-demo-1-items-expiring-today`), not `ttps-…`.
- **S6 sub-agents:** sub-agent cards in #5's chat, each with its own tool calls.
- **S5 needs attention:** the *Needs approval: …* notification and the status bar's
  `1 needs attention`, with #3 marked **Needs attention** in the task list.
- **S4a changes:** **Show All Changes Since Base** on #1: the small diff in `PantryRepository.kt`
  and the new test.
- **S7 your scripts:** `.wrangler.json` and `scripts/wrangler/setup.sh` split beside task #6's
  setup card (`▸ This task's server runs on http://localhost:808x`).
- **S9 clean up:** the Clean Up Merged Tasks dialog listing #1, with **Also delete their
  branches** ticked.

| Still | Filename |
| -- | -- |
 | S1 hero  | hero-2-1920.jpg |
  | S2 new task | s2-new-task-1920.jpg|
| S8 side by side| s8-side-by-side-1920.jpg |


## Video

One continuous take of 30–40 minutes. Cut it into clips, then build a promo from the clips.

### Clips

| Clip | Scenes | Shows | Length |
|---|---|---|---|
| **A** Opening | 1 | Empty task list, pointer on **New Task…** (optional) | 2–5 s |
| **B** Start a task from an issue | 2.1–2.3 | Paste the URL, Create Task, setup card, send the prompt | ~20 s |
| **C** Know when a task needs you | 5, then 9.1 | #3 asks, notification and status bar, then **Yes** and back to Working | 12–40 s |
| **D** Several agents at once | 7 | A slow pan over the task list in its mixed states | ~8 s |
| **E** Agents run and test the app in parallel | 8 | Quick cuts between the three smoke tests on ports 8081–8083 | 10–15 s |
| **F** Review and clean up | 9.2, 11.2–11.3 | Changes since base, then Clean Up Merged and the task disappearing | ~15 s |
| **G** Agent in a terminal | 12 | `claude` in a terminal, its status in the task list (optional) | — |

### Promo cut, 60–90 s

| Order | Clip | Length |
|---|---|---|
| 1 | A Opening | 2 s |
| 2 | D Several agents at once | 8 s |
| 3 | B Start a task from an issue | 15 s |
| 4 | E Parallel smoke tests | 12 s |
| 5 | C Needs attention | 12 s |
| 6 | F Review and clean up | 12 s |
| 7 | Closing frame (scene 13) | 5 s |

Speed up the waiting parts 4–8×, or cut them. Never show a spinner for more than a second.

**Feature clips** (optional, for YouTube or the README): B, C, E and F each stand alone at 15–40 s.

## Before each take

- Run `./gradlew -p demo-robot -q run --args=reset`, which runs `check`: a take refuses to start
  from a demo repository that still holds the last take's merge or tasks.
- The take's timestamps come from the robot's log. Write them down to find each 📷.
