package io.github.mlehmoine.wrangler.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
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
            append("${request.agentName} needs you to sign in before it can start.")
            methods.filter { !it.description.isNullOrBlank() }.forEach { append("\n\n${it.name}: ${it.description}") }
        }
        val buttons = methods.map { it.name } + "Cancel"
        val choice = Messages.showDialog(project, text, "Sign In to ${request.agentName}", buttons.toTypedArray(), 0, Messages.getQuestionIcon())
        val method = methods.getOrNull(choice) ?: return@withContext null
        if (method.type == "terminal" && project != null) runInTerminal(project, request, method, workingDir)
        method
    }

    private fun runInTerminal(project: Project, request: SignInRequest, method: AuthMethod, workingDir: String) {
        val env = request.env + method.env
        val line = (env.map { (k, v) -> "$k=${quote(v)}" } + (request.command + method.args).map(::quote)).joinToString(" ")
        TerminalToolWindowManager.getInstance(project)
            .createShellWidget(workingDir, "Sign in: ${request.agentName}", true, true)
            .sendCommandToExecute(line)
    }

    private fun quote(s: String) =
        if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "-_./:=@%+," }) s else "'" + s.replace("'", "'\\''") + "'"
}
