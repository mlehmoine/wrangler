package io.github.mlehmoine.wrangler.agents

import com.intellij.openapi.util.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Agents other than Claude Code running in a task's worktree (DESIGN §4.2.2): found by their process, so only
 * "running" or not. Your own processes whose working directory is inside the worktree. Not on Windows, where a
 * process's working directory can't be read.
 */
object TerminalAgents {
    /** Executable (or script) name → agent. Claude Code isn't here: it reports through hooks. */
    val KNOWN = linkedMapOf(
        "gemini" to "Gemini CLI", "codex" to "Codex", "opencode" to "OpenCode", "cursor-agent" to "Cursor Agent",
        "aider" to "Aider", "goose" to "Goose", "amp" to "Amp", "qwen" to "Qwen Code", "copilot" to "GitHub Copilot CLI",
        "crush" to "Crush", "auggie" to "Auggie", "kiro-cli" to "Kiro", "droid" to "Factory Droid",
    )

    /** npm packages run by node directly (`node …/node_modules/@google/gemini-cli/dist/index.js`). */
    private val PACKAGES = linkedMapOf(
        "@google/gemini-cli" to "Gemini CLI", "@openai/codex" to "Codex", "opencode-ai" to "OpenCode",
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
        if (exe !in RUNTIMES && !exe.startsWith("python")) return null
        val script = args.firstOrNull { !it.startsWith("-") } ?: return null
        return KNOWN[name(script)] ?: PACKAGES.entries.firstOrNull { script.contains(it.key) }?.value
    }

    /** Task id → the agent running in its worktree ([worktrees]: task id → worktree). */
    fun detect(worktrees: Map<String, Path>): Map<String, String> {
        if (worktrees.isEmpty() || SystemInfo.isWindows) return emptyMap()
        val me = ProcessHandle.current().info().user().orElse(null)
        val agents = ProcessHandle.allProcesses().toList().mapNotNull { p ->
            val info = p.info()
            if (me != null && info.user().orElse(null) != me) return@mapNotNull null
            agentOf(info.command().orElse(null), info.arguments().map { it.toList() }.orElse(emptyList()))?.let { p.pid() to it }
        }.toMap()
        if (agents.isEmpty()) return emptyMap()
        val roots = worktrees.mapValues { (_, p) -> p.toAbsolutePath().normalize() }
        val found = HashMap<String, String>()
        for ((pid, cwd) in cwds(agents.keys)) {
            val task = roots.entries.filter { cwd.startsWith(it.value) }.maxByOrNull { it.value.nameCount }?.key ?: continue
            found[task] = agents.getValue(pid)
        }
        return found
    }

    private fun cwds(pids: Collection<Long>): Map<Long, Path> =
        if (SystemInfo.isLinux) pids.mapNotNull { pid ->
            runCatching { pid to Files.readSymbolicLink(Path.of("/proc/$pid/cwd")) }.getOrNull()
        }.toMap()
        else lsofCwds(pids)

    /** macOS: one `lsof` for all of them; `-Fpn` prints `p<pid>` then `n<path>` lines. */
    private fun lsofCwds(pids: Collection<Long>): Map<Long, Path> = runCatching {
        val p = ProcessBuilder("lsof", "-a", "-d", "cwd", "-Fpn", "-p", pids.joinToString(",")).redirectErrorStream(false).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
        parseLsof(out)
    }.getOrDefault(emptyMap())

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
