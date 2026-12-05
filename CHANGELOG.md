# Changelog

## [Unreleased]

### Added

- Tasks in the main checkout offer agents file access through the IDE: reads see unsaved editor changes, writes land in open editors with undo and Local History, never overwrite edits the agent hasn't seen, and stay inside the project. Used by agents that support ACP file access (Claude Code reads and writes files itself).
- A task's setup script output streams into a card at the top of its chat, and stays there after a restart.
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
