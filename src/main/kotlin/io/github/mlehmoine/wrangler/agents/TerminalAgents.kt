package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.util.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Agents running in a task's worktree (DESIGN §4.2.2), found by their process: your own processes whose working
 * directory is inside the worktree, except the agents Wrangler runs in its chats. Other agents are only "running" or
 * not; for Claude Code, which reports through hooks, it tells whether the session is still there. Not on Windows,
 * where a process's working directory can't be read.
 */
object TerminalAgents {
    const val CLAUDE = "Claude Code"

    /** Executable (or script) name → agent. */
    val KNOWN = linkedMapOf(
        "claude" to CLAUDE,
        "gemini" to "Gemini CLI", "codex" to "Codex", "opencode" to "OpenCode", "cursor-agent" to "Cursor Agent",
        "aider" to "Aider", "goose" to "Goose", "amp" to "Amp", "qwen" to "Qwen Code", "copilot" to "GitHub Copilot CLI",
        "crush" to "Crush", "auggie" to "Auggie", "kiro-cli" to "Kiro", "droid" to "Factory Droid",
    )

    /** npm packages run by node directly (`node …/node_modules/@google/gemini-cli/dist/index.js`). */
    private val PACKAGES = linkedMapOf(
        "@anthropic-ai/claude-code" to CLAUDE, "@google/gemini-cli" to "Gemini CLI", "@openai/codex" to "Codex", "opencode-ai" to "OpenCode",
        "@sourcegraph/amp" to "Amp", "@qwen-code/" to "Qwen Code", "@github/copilot" to "GitHub Copilot CLI",
    )
    private val RUNTIMES = setOf("node", "bun", "deno", "python", "python3")

    /** The agent a process runs, from its command line; null for anything else. */
    fun agentOf(command: String?, args: List<String>): String? {
        fun name(p: String) = p.substringAfterLast('/').substringAfterLast('\\')
            .removeSuffix(".exe").removeSuffix(".cmd").removeSuffix(".js").removeSuffix(".mjs")
        // Lower case: macOS's Python runs as `Python`.
        val exe = command?.let(::name)?.lowercase() ?: return null
        KNOWN[exe]?.let { return it }
        // Claude Code's native install runs as …/claude/versions/<version>.
        if (command.replace('\\', '/').contains("/claude/versions/")) return CLAUDE
        if (exe !in RUNTIMES && !exe.startsWith("python")) return null
        val script = args.firstOrNull { !it.startsWith("-") } ?: return null
        return KNOWN[name(script)] ?: PACKAGES.entries.firstOrNull { script.contains(it.key) }?.value
    }

    /**
     * Task id → the agents running in its worktree ([worktrees]: task id → worktree); null when processes can't be
     * looked at (Windows, or `lsof` failed). Processes in the trees of [excluded] (the chats' agents) don't count.
     */
    fun detect(worktrees: Map<String, Path>, excluded: Set<Long> = emptySet()): Map<String, List<String>>? {
        if (SystemInfo.isWindows) return null
        if (worktrees.isEmpty()) return emptyMap()
        val me = ProcessHandle.current().info().user().orElse(null)
        val agents = ProcessHandle.allProcesses().toList().mapNotNull { p ->
            val info = p.info()
            if (me != null && info.user().orElse(null) != me) return@mapNotNull null
            val agent = agentOf(info.command().orElse(null), info.arguments().map { it.toList() }.orElse(emptyList())) ?: return@mapNotNull null
            if (excluded.isNotEmpty() && generateSequence(p) { it.parent().orElse(null) }.any { it.pid() in excluded }) return@mapNotNull null
            p.pid() to agent
        }.toMap()
        if (agents.isEmpty()) return emptyMap()
        // Real paths: that's what the system reports as a process's directory (/tmp is /private/tmp on macOS).
        val roots = worktrees.mapValues { (_, p) -> runCatching { p.toRealPath() }.getOrElse { p.toAbsolutePath().normalize() } }
        val found = HashMap<String, MutableList<String>>()
        // Couldn't look (lsof failed or hung): not the same as finding nothing, which would end live sessions.
        val cwds = cwds(agents.keys) ?: return null
        for ((pid, cwd) in cwds) {
            val task = roots.entries.filter { cwd.startsWith(it.value) }.maxByOrNull { it.value.nameCount }?.key ?: continue
            found.getOrPut(task) { mutableListOf() } += agents.getValue(pid)
        }
        return found
    }

    private fun cwds(pids: Collection<Long>): Map<Long, Path>? =
        if (SystemInfo.isLinux) pids.mapNotNull { pid ->
            runCatching { pid to Files.readSymbolicLink(Path.of("/proc/$pid/cwd")) }.getOrNull()
        }.toMap()
        else lsofCwds(pids)

    /**
     * macOS: one `lsof` for all of them; `-Fpn` prints `p<pid>` then `n<path>` lines. Its output goes to a file, so the
     * timeout holds even when lsof hangs (it can, on a stale network mount) or writes more than a pipe holds.
     */
    private fun lsofCwds(pids: Collection<Long>): Map<Long, Path>? {
        val out = Files.createTempFile("wrangler-lsof", ".txt")
        return try {
            val p = ProcessBuilder("lsof", "-w", "-a", "-d", "cwd", "-Fpn", "-p", pids.joinToString(","))
                .redirectOutput(out.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            if (!p.waitFor(5, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
            parseLsof(Files.readString(out))
        } catch (e: Exception) {
            null
        } finally {
            Files.deleteIfExists(out)
        }
    }

    internal fun parseLsof(out: String): Map<Long, Path> {
        val result = HashMap<Long, Path>()
        var pid: Long? = null
        for (line in out.lineSequence()) when {
            line.startsWith("p") -> pid = line.drop(1).toLongOrNull()
            line.startsWith("n") && pid != null -> runCatching { result[pid] = Path.of(line.drop(1)) }
        }
        return result
    }
}
