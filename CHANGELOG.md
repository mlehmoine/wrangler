# Changelog

## [Unreleased]

### Added

- Code blocks in the chat, and tool output, have a **Copy** button that copies the whole block.

### Fixed

- You can select a link in the chat: a drag that starts on a link selects text, and a click still opens the link. Before, pressing on a link stopped the selection, so a URL couldn't be selected and copied. Code blocks show the text cursor rather than the arrow, and a permission's command can be selected (#27).
- Opening a chat shows its newest messages: the transcript starts at the bottom, and stays there as history loads and messages stream in, unless scrolled up to read earlier messages (#26).

## [0.2.0]

### Added

- Claude Code chats say when Claude Code is ignoring the project's permission allowlist (`permissions.allow` in `.claude/settings.json`) because the folder hasn't been trusted yet, and how to trust it. Until then, it asks before running commands the project allows.

### Fixed

- A sub-agent started in the background no longer shows Claude Code's internal "Async agent launched" result, with the agent's ID, in its card. The card says **Running in the background.** instead (#20).
- A **Sub-agent** card in the chat stays running until its sub-agent is done, and its duration runs to the sub-agent's last call. A sub-agent Claude Code starts in the background no longer shows ✓ after a few seconds while it's still at work (#21).
- A task now shows **Stalled** while its agent runs a long, quiet command, within a few seconds of the **Stalled after** setting. Claude Code's empty progress updates, sent every 30 seconds, no longer count as activity, including the first one, and stalls are checked every 5 seconds instead of every 30 (#18).
- Two chats split side by side can be resized: the divider between them moves, and a narrow chat's header controls wrap onto more rows (#11).
- **Clean Up Merged Tasks…** now includes merged tasks whose agent is idle, and stops the agent as part of removing the task. Only a working agent (or one waiting for permission) still holds a task back. When nothing qualifies, it says why each merged task was left out (#16).

## [0.1.0]

First release.

### Added

- Tasks, each with its own git worktree and branch, created from a base branch or adopted from an existing worktree.
- A chat per task with the agent over the Agent Client Protocol: tool calls, plans, file edits and permission requests shown inline; modes, models and effort levels chosen per chat.
- Claude Code built in, using your Claude login, with Claude in Chrome support.
- Agents from the ACP Registry (downloaded and kept up to date), custom ACP agents by command, and agents from `~/.jetbrains/acp.json`. Sign-in when an agent asks for it.
- A task list showing each agent's status, with changes and branch history for each task.
- `.wrangler.json` for branch naming, the base branch, and setup and teardown scripts.
- Safe removal: uncommitted work is committed as WIP, kept, or discarded only after confirmation.
- A one-time import of tasks and settings from Fart, Wrangler's earlier name.
- **Report on GitHub** in the IDE's error dialog: opens a new GitHub issue filled in with the error and versions, for review before submitting.
- The task list, when there are no tasks, offers New Task… and says what a task is.
- Notification actions that fix the problem: Show setup log and Retry setup when setup fails or did not run, Open plugin settings when the Fart plugin is still enabled. Attention notifications offer Don't show again.
- Chat: ↑ in the message box recalls your earlier messages in the chat, newest first; ↓ goes back to what you were typing.
- Tasks in the main checkout offer agents file access through the IDE: reads see unsaved editor changes, writes land in open editors with undo and Local History, never overwrite edits the agent hasn't seen, and stay inside the project. Used by agents that support ACP file access (Claude Code reads and writes files itself).
- A task's setup script output streams into a card at the top of its chat, and stays there after a restart.
- **Stalled** status: a working agent that has sent nothing for 10 minutes (configurable, or off) is flagged in the task list.
- Notifications when a task needs you, finishes its turn, or stalls; not for the chat you're looking at, and optionally as system notifications while the IDE is in the background.
- Status bar widget: `2 need attention · 3 working` (empty when no task needs a look); click to show the task list.
- **Watch Agents in Terminal** (task menu): Claude Code you start yourself in a task's worktree reports its status, plan and last reply to the task list, through hooks in the worktree's `.claude/settings.local.json`, and its conversation shows read-only in the task's chat. Other agents (Gemini CLI, Codex, OpenCode, Aider and more) show as running (not on Windows).
- **Continue in Terminal** and **Take Over in Chat** (task menu): move a Claude Code session between the chat and `claude --resume` in a terminal, history included.
- Starting a chat's agent while an agent runs in the task's terminal asks first.
- Task status icons of Wrangler's own, for light and dark themes.
- When a session can't be resumed, the chat says its earlier messages are kept as a read-only record and the agent starts without them.
- GitHub issue and Jira issue URLs in the New Task dialog, as with Linear. A title typed after any issue URL names the task.
- **Clean Up Merged Tasks…** (task list toolbar): removes tasks that are clean, stopped and merged into their base, after you confirm the list.
- Agents get the MCP servers in the repository's `.mcp.json` (Claude Code already reads it itself). Only in trusted projects, after you approve the file's contents; turn it off in Settings → Tools → Wrangler.
- Agent replies render GitHub tables, ~~strikethrough~~ and bare links. Links to files open them in the editor.
- Sub-agents: when Claude Code starts sub-agents, the task list shows how many are at work and what each is doing, and the chat shows each sub-agent's tool calls inside the card that started it. Also for Claude Code in the terminal.
- When the agent carries on by itself after its turn (for example when a command it left running in the background finishes), the task shows it working again, then done and unread, with a notification.
