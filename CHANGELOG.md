# Changelog

## [Unreleased]

### Added

- Tasks in the main checkout offer agents file access through the IDE: reads see unsaved editor changes, writes land in open editors with undo and Local History, never overwrite edits the agent hasn't seen, and stay inside the project. Used by agents that support ACP file access (Claude Code reads and writes files itself).
- A task's setup script output streams into a card at the top of its chat, and stays there after a restart.
- **Stalled** status: a working agent that has sent nothing for 10 minutes (configurable, or off) is flagged in the task list.
- Notifications when a task needs you, finishes its turn, or stalls; not for the chat you're looking at, and optionally as system notifications while the IDE is in the background.
- Status bar widget: `Wrangler: 2 need you · 3 working`; click to show the task list.
- **Watch Agents in Terminal** (task menu): Claude Code you start yourself in a task's worktree reports its status, plan and last reply to the task list, through hooks in the worktree's `.claude/settings.local.json`, and its conversation shows read-only in the task's chat. Other agents (Gemini CLI, Codex, OpenCode, Aider and more) show as running (not on Windows).
- **Continue in Terminal** and **Take Over in Chat** (task menu): move a Claude Code session between the chat and `claude --resume` in a terminal, history included.
- Starting a chat's agent while an agent runs in the task's terminal asks first.
- Task status icons of Wrangler's own, for light and dark themes.
- When a session can't be resumed, the chat says its earlier messages are kept as a read-only record and the agent starts without them.
- GitHub issue and Jira issue URLs in the New Task dialog, as with Linear. A title typed after any issue URL names the task.
- **Clean Up Merged Tasks…** (task list toolbar): removes tasks that are clean, stopped and merged into their base, after you confirm the list.
- Agents get the MCP servers in the repository's `.mcp.json` (Claude Code already reads it itself). Only in trusted projects, after you approve the file's contents; turn it off in Settings → Tools → Wrangler.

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
