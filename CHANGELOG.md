# Changelog

## [Unreleased]

### Added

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

### Fixed

- Following the IntelliJ UI guidelines: the Wrangler tool window only appears in git repositories (like the status bar widget), has a 20×20 icon for the New UI, and the notification action reads "Open chat" (sentence case).
- UI text follows the IntelliJ punctuation and writing guidelines: no contractions, straight single quotes around names, and messages no longer address the user. The **Needs you** status is now **Needs attention**.
- Wrangler's UI text is in `messages/WranglerBundle.properties`, ready for translation.
- Chat: your messages no longer blend into the agent's replies: they're marked with an accent bar, a tint and "You".
- The agent's messages after its turn had ended (from work it left running in the background) no longer stay "streaming" forever.
- Observed mode: events from hooks running at the same time are no longer lost or mixed; Wrangler's own chat sessions no longer show up as terminal sessions; a terminal session that was closed or killed stops showing as running.
- Take Over in Chat no longer deletes the chat's copy of a session when the session can't be resumed.
- Remove Task and Clean Up wait while setup runs or an agent runs in the task's terminal, and never discard files written while the teardown script ran. Clean Up no longer offers tasks whose branch was never committed on. A clean worktree with submodules can be removed.
- "Use existing branch" works for a branch that exists only on the remote.
- An agent that sends a malformed message, or stops reading, no longer leaves its chat stuck; Stop ends a download in progress.
- Agents working in the main checkout can't overwrite edits you made after they last read the file, even once the IDE has saved them.
- The MCP approval dialog shows which of your environment variables each server would get.
- A setup script that never ends (one that starts a server in the foreground) can be cancelled from its progress indicator; it no longer holds the task in "Setting up" until the IDE restarts.
- An invalid `.wrangler.json` is reported when a task is created or removed, instead of setup and teardown being skipped silently.
- Nothing starts in a task's chat while the task is being removed; a removed task's agent is stopped, and its logs are deleted.
- A worktree whose submodules hold unpushed commits, stashes or changes is never force-removed, even when the repository hides submodule changes from `git status`.
- Observed mode: large hook inputs no longer make Claude Code report a hook error; a failed process check no longer ends a running terminal session; `.claude/settings.local.json` is no longer rewritten on every start.
- Agents in the main checkout can write to files with a byte-order mark, and can't write through a link to a file outside the project that doesn't exist yet.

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
