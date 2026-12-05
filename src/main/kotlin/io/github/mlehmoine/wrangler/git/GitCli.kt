package io.github.mlehmoine.wrangler.git

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.nio.file.Path

data class GitResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok get() = exitCode == 0
    fun orThrow(): GitResult = if (ok) this else throw GitException(stderr.ifBlank { stdout }.trim(), this)
}

class GitException(message: String, val result: GitResult) : Exception(message)

/** Thin wrapper over the `git` executable. Never used with destructive flags (DESIGN §3.6 rule 1). */
class GitCli(private val executable: String = "git") {
    suspend fun run(cwd: Path, vararg args: String): GitResult = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(listOf(executable) + args)
            .directory(cwd.toFile())
            .also {
                it.environment()["GIT_TERMINAL_PROMPT"] = "0"
                it.environment()["LC_ALL"] = "C"
            }
            .start()
        process.outputStream.close()
        coroutineScope {
            val out = async(Dispatchers.IO) { process.inputStream.readBytes().toString(Charsets.UTF_8) }
            val err = async(Dispatchers.IO) { process.errorStream.readBytes().toString(Charsets.UTF_8) }
            val code = runInterruptible { process.waitFor() }
            GitResult(code, out.await(), err.await())
        }
    }
}
