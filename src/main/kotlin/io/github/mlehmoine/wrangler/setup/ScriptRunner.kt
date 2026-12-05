package io.github.mlehmoine.wrangler.setup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration

data class ScriptResult(val exitCode: Int?, val info: Map<String, String>, val timedOut: Boolean = false) {
    val success get() = exitCode == 0 && !timedOut
}

/**
 * Runs a project setup/teardown script (DESIGN §3.7): directly (no shell), cwd = worktree,
 * `WRANGLER_*` env, stdout+stderr streamed line by line. Cancelling the coroutine kills the whole process tree.
 */
class ScriptRunner(private val mainCheckout: Path) {

    suspend fun run(
        command: ScriptCommand,
        context: ScriptContext,
        timeout: Duration? = null,
        onOutput: (String) -> Unit,
    ): ScriptResult = withContext(Dispatchers.IO) {
        val outputFile = Path.of(context.outputFile)
        Files.createDirectories(outputFile.parent)
        Files.deleteIfExists(outputFile)
        Files.createFile(outputFile)

        val argv = command.argv.toMutableList()
        argv[0] = resolveExecutable(argv[0])
        val process = ProcessBuilder(argv)
            .directory(Path.of(context.worktree).toFile())
            .redirectErrorStream(true)
            .also { it.environment().putAll(context.environment()) }
            .start()
        process.outputStream.close()

        try {
            val exit = coroutineScope {
                launch {
                    runInterruptible {
                        process.inputStream.bufferedReader().useLines { lines -> lines.forEach(onOutput) }
                    }
                }
                if (timeout != null) withTimeoutOrNull(timeout) { runInterruptible { process.waitFor() } }
                else runInterruptible { process.waitFor() }
            }
            if (exit == null) {
                killTree(process)
                return@withContext ScriptResult(null, readInfo(outputFile), timedOut = true)
            }
            ScriptResult(exit, readInfo(outputFile))
        } catch (e: CancellationException) {
            killTree(process)
            throw e
        }
    }

    /** Relative script paths resolve against the main checkout, so the current script runs even on old bases. */
    private fun resolveExecutable(exe: String): String {
        if (!exe.contains('/') && !exe.contains('\\')) return exe   // bare command: PATH lookup
        val p = Path.of(exe)
        return if (p.isAbsolute) exe else mainCheckout.resolve(p).normalize().toString()
    }

    private fun readInfo(file: Path): Map<String, String> =
        runCatching { WranglerOutput.parse(Files.readString(file)) }.getOrDefault(emptyMap())

    companion object {
        fun killTree(process: Process) {
            val handle = process.toHandle()
            handle.descendants().forEach { it.destroy() }
            handle.destroy()
            if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                handle.descendants().forEach { it.destroyForcibly() }
                handle.destroyForcibly()
            }
        }
    }
}
