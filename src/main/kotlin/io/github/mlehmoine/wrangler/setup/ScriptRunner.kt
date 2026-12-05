package io.github.mlehmoine.wrangler.setup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import io.github.mlehmoine.wrangler.util.Processes

/** [cancelled]: the user stopped it (exit code null). */
data class ScriptResult(val exitCode: Int?, val info: Map<String, String>, val cancelled: Boolean = false) {
    val success get() = exitCode == 0
}

/**
 * Runs a project setup/teardown script (DESIGN §3.7): directly (no shell), cwd = worktree, `WRANGLER_*` env,
 * stdout+stderr appended to a log file. Cancelling the coroutine kills the whole process tree.
 *
 * Output goes straight to the file rather than through a pipe: a script that starts a background server (`dev &`)
 * leaves it holding the output, and a pipe reader would then wait for that server to exit.
 */
class ScriptRunner(private val mainCheckout: Path) {

    suspend fun run(command: ScriptCommand, context: ScriptContext, log: Path): ScriptResult = withContext(Dispatchers.IO) {
        val outputFile = Path.of(context.outputFile)
        Files.createDirectories(outputFile.parent)
        Files.deleteIfExists(outputFile)
        Files.createFile(outputFile)

        val argv = command.argv.toMutableList()
        argv[0] = resolveExecutable(mainCheckout, argv[0])
        val process = ProcessBuilder(argv)
            .directory(Path.of(context.worktree).toFile())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
            // The login shell's environment (PATH from nvm, Homebrew…), as agents get: an IDE started from the Dock
            // doesn't have it. Then Wrangler's variables.
            .also { it.environment().putAll(com.intellij.util.EnvironmentUtil.getEnvironmentMap()); it.environment().putAll(context.environment()) }
            .start()
        process.outputStream.close()
        try {
            ScriptResult(runInterruptible { process.waitFor() }, readInfo(outputFile))
        } catch (e: CancellationException) {
            Processes.killTree(process)
            throw e
        }
    }

    private fun readInfo(file: Path): Map<String, String> =
        runCatching { WranglerOutput.parse(io.github.mlehmoine.wrangler.util.TextFiles.read(file)) }.getOrDefault(emptyMap())

    companion object {
        /** True when [exe] names a file (relative or absolute) rather than a command looked up on PATH. */
        fun isPath(exe: String) = exe.contains('/') || exe.contains('\\')

        /** Relative script paths resolve against the main checkout, so the current script runs even on old bases. */
        fun resolveExecutable(mainCheckout: Path, exe: String): String {
            if (!isPath(exe)) return exe
            val p = Path.of(exe)
            return if (p.isAbsolute) exe else mainCheckout.resolve(p).normalize().toString()
        }
    }
}
