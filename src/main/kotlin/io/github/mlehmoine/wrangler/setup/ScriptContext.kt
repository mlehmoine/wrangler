package io.github.mlehmoine.wrangler.setup

/** Values passed to setup/teardown scripts as `WRANGLER_*` environment variables (DESIGN §3.7). */
data class ScriptContext(
    val event: Event,
    val taskId: String,
    val taskName: String,
    val taskSlug: String,
    val taskNumber: Int?,
    val branch: String,
    val baseBranch: String,
    val worktree: String,
    val mainCheckout: String,
    val ticketId: String?,
    val ticketUrl: String?,
    val outputFile: String,
    /** Task info reported by setup, passed back to teardown as `WRANGLER_INFO_<KEY>`. */
    val info: Map<String, String> = emptyMap(),
    /** Also pass every variable under its old `FART_` name, for scripts written before the rename. */
    val legacyNames: Boolean = false,
) {
    enum class Event(val value: String) { SETUP("setup"), TEARDOWN("teardown") }

    fun environment(): Map<String, String> {
        val env = current()
        return if (legacyNames) env + env.mapKeys { (k, _) -> "FART_" + k.removePrefix("WRANGLER_") } else env
    }

    private fun current(): Map<String, String> = buildMap {
        put("WRANGLER_EVENT", event.value)
        put("WRANGLER_TASK_ID", taskId)
        put("WRANGLER_TASK_NAME", taskName)
        put("WRANGLER_TASK_SLUG", taskSlug)
        put("WRANGLER_TASK_NUMBER", taskNumber?.toString().orEmpty())
        put("WRANGLER_BRANCH", branch)
        put("WRANGLER_BASE_BRANCH", baseBranch)
        put("WRANGLER_WORKTREE", worktree)
        put("WRANGLER_MAIN_CHECKOUT", mainCheckout)
        put("WRANGLER_TICKET_ID", ticketId.orEmpty())
        put("WRANGLER_TICKET_URL", ticketUrl.orEmpty())
        put("WRANGLER_OUTPUT", outputFile)
        if (event == Event.TEARDOWN) info.forEach { (k, v) -> put("WRANGLER_INFO_$k", v) }
    }
}

/** Parses `KEY=VALUE` lines a script wrote to `$WRANGLER_OUTPUT`. Keys `[A-Z0-9_]+`, single-line values; anything else is ignored. */
object WranglerOutput {
    private val LINE = Regex("^([A-Z0-9_]+)=(.*)$")

    fun parse(text: String): Map<String, String> = buildMap {
        text.lineSequence()
            .map { it.removeSuffix("\r") }
            .mapNotNull { LINE.matchEntire(it) }
            .forEach { put(it.groupValues[1], it.groupValues[2]) }
    }
}
