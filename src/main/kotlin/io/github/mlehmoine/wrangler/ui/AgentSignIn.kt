package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import io.github.mlehmoine.wrangler.agents.AuthMethod
import io.github.mlehmoine.wrangler.agents.SignInRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.plugins.terminal.TerminalToolWindowManager

/**
 * Asks how to sign in to an agent that requires it. `agent` methods are done by the agent itself (often in a
 * browser); `terminal` methods run the agent's own sign-in in an IDE terminal; `env_var` methods only need
 * a variable set. Returns the chosen method, or null when cancelled.
 */
object AgentSignIn {
    suspend fun choose(project: Project?, request: SignInRequest, workingDir: String): AuthMethod? = withContext(Dispatchers.EDT) {
        val methods = request.methods
        val text = buildString {
            append(WranglerBundle.message("agentSignIn.message", request.agentName))
            methods.filter { !it.description.isNullOrBlank() }.forEach { append("\n\n${it.name}: ${it.description}") }
        }
        val buttons = methods.map { it.name } + WranglerBundle.message("agentSignIn.cancel")
        val choice = Messages.showDialog(project, text, WranglerBundle.message("agentSignIn.title", request.agentName), buttons.toTypedArray(), 0, Messages.getQuestionIcon())
        val method = methods.getOrNull(choice) ?: return@withContext null
        if (method.type == "terminal" && project != null) runInTerminal(project, request, method, workingDir)
        method
    }

    private fun runInTerminal(project: Project, request: SignInRequest, method: AuthMethod, workingDir: String) {
        TerminalToolWindowManager.getInstance(project)
            .createShellWidget(workingDir, WranglerBundle.message("agentSignIn.terminalTab", request.agentName), true, true)
            .sendCommandToExecute(commandLine(request, method, SystemInfo.isWindows))
    }

    /**
     * The line typed into the terminal: the agent's command and environment with the method's arguments and variables,
     * so the sign-in lands where the agent will look (e.g. a `CLAUDE_CONFIG_DIR`). The line is shown and kept in the
     * shell's history, so of the agent's own variables only those naming places (homes, config dirs, paths) are
     * passed, never ones that could be secret (keys, tokens, URLs with passwords). Names that aren't plain
     * identifiers are dropped.
     */
    internal fun commandLine(request: SignInRequest, method: AuthMethod, windows: Boolean): String {
        val env = (request.env.filterKeys { PLACE.containsMatchIn(it) && !SECRET.containsMatchIn(it) } + method.env)
            .filterKeys { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }
        val argv = request.command + method.args
        return if (windows) {
            // PowerShell, the IDE terminal's default shell on Windows.
            (env.map { (k, v) -> "\$env:$k=${psQuote(v)};" } + ("& " + argv.joinToString(" ", transform = ::psQuote))).joinToString(" ")
        } else {
            (env.map { (k, v) -> "$k=${shQuote(v)}" } + argv.map(::shQuote)).joinToString(" ")
        }
    }

    private fun shQuote(s: String) =
        if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "-_./:=@%+," }) s else "'" + s.replace("'", "'\\''") + "'"

    private val PLACE = Regex("HOME|DIR|PATH|CONFIG|XDG_", RegexOption.IGNORE_CASE)
    private val SECRET = Regex("KEY|TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL|AUTH|COOKIE|SESSION", RegexOption.IGNORE_CASE)

    private fun psQuote(s: String) = "'" + s.replace("'", "''") + "'"
}
