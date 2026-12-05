package io.github.mlehmoine.wrangler.ui

import com.intellij.openapi.util.text.StringUtil
import io.github.mlehmoine.wrangler.tasks.WranglerModel
import io.github.mlehmoine.wrangler.tasks.TaskRecord

/** Tooltip: branch, base, ticket, git summary, warnings, task info from setup (DESIGN §6.1). */
object TaskTooltip {
    fun html(t: TaskRecord, model: WranglerModel): String = buildString {
        fun e(s: String) = Html.escape(s)
        append("<html><b>").append(e(t.name)).append("</b>")
        append("<br>Branch: ").append(e(t.branch.ifEmpty { "(detached)" }))
        if (!t.mainCheckout) append(" ← ").append(e(t.baseBranch))
        t.ticketUrl?.let { append("<br>Ticket: ").append(e(it)) }
        append("<br>Status: ").append(model.status(t).label)
        model.agents[t.id]?.activity?.let { append("<br>").append(e(it)) }
        model.git[t.id]?.let { g ->
            val parts = mutableListOf<String>()
            g.status?.entries?.size?.takeIf { it > 0 }?.let { parts += "$it changed" }
            g.vsBase?.let { if (it.ahead > 0) parts += "↑${it.ahead}"; if (it.behind > 0) parts += "base moved (↓${it.behind})" }
            if (parts.isNotEmpty()) append("<br>").append(e(parts.joinToString(" · ")))
            g.warnings.forEach { append("<br>⚠ ").append(e(it)) }
        }
        t.info.forEach { (k, v) -> append("<br>").append(e(k)).append(" = ").append(e(v)) }
        if (!t.mainCheckout) append("<br><span style='color:gray'>").append(e(t.worktreePath)).append("</span>")
        append("</html>")
    }
}

/** Swing renders any label or tooltip text that starts with `<html>` as HTML: text from agents and git goes through here. */
object Html {
    fun escape(s: String): String = StringUtil.escapeXmlEntities(s)

    /** [s] shown as plain text, whatever it contains. */
    fun plain(s: String): String = "<html>" + escape(s).replace("\n", "<br>") + "</html>"
}
