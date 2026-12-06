package io.github.mlehmoine.wrangler.util

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.diagnostic.ErrorReportSubmitter
import com.intellij.openapi.diagnostic.IdeaLoggingEvent
import com.intellij.openapi.diagnostic.SubmittedReportInfo
import com.intellij.util.Consumer
import io.github.mlehmoine.wrangler.WranglerBundle
import java.awt.Component
import java.net.URLEncoder

/**
 * "Report to Wrangler" in the IDE's error dialog: opens a new GitHub issue in the browser, filled in with the error and
 * versions. Nothing is sent until the user reviews it and submits it on GitHub (no token, no hidden upload).
 */
class GitHubErrorReporter : ErrorReportSubmitter() {
    override fun getReportActionText() = WranglerBundle.message("errorReporter.action")

    override fun submit(
        events: Array<out IdeaLoggingEvent>, additionalInfo: String?, parentComponent: Component,
        consumer: Consumer<in SubmittedReportInfo>,
    ): Boolean {
        val event = events.firstOrNull() ?: return false
        val app = ApplicationInfo.getInstance()
        BrowserUtil.browse(issueUrl(
            message = event.throwableText.lineSequence().firstOrNull().orEmpty().ifBlank { event.message.orEmpty() },
            stackTrace = event.throwableText,
            description = additionalInfo,
            pluginVersion = pluginDescriptor?.version ?: "unknown",
            ide = "${app.fullApplicationName} (${app.build.asString()})",
            os = "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})",
        ))
        consumer.consume(SubmittedReportInfo(SubmittedReportInfo.SubmissionStatus.NEW_ISSUE))
        return true
    }

    companion object {
        const val NEW_ISSUE = "https://github.com/mlehmoine/wrangler/issues/new"
        /** GitHub refuses longer URLs; the stack trace is cut to fit. */
        const val MAX_URL = 7_500

        /** The new-issue URL: the stack trace is shortened (from its end) until the URL fits in [MAX_URL]. */
        fun issueUrl(message: String, stackTrace: String, description: String?, pluginVersion: String, ide: String, os: String): String {
            val title = message.take(120)
            fun url(trace: String): String {
                val body = buildString {
                    if (!description.isNullOrBlank()) append(description.trim()).append("\n\n")
                    append("**Wrangler** ").append(pluginVersion).append("  \n")
                    append("**IDE** ").append(ide).append("  \n")
                    append("**OS** ").append(os).append("\n\n")
                    append("```\n").append(trace.trimEnd()).append("\n```\n")
                }
                return "$NEW_ISSUE?labels=bug&title=${enc(title)}&body=${enc(body)}"
            }
            var trace = stackTrace
            var result = url(trace)
            while (result.length > MAX_URL && trace.isNotEmpty()) {
                trace = trace.take((trace.length * 0.8).toInt()).substringBeforeLast('\n') + "\n…"
                if (trace == "\n…") trace = ""
                result = url(trace)
            }
            return result
        }

        private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")
    }
}
