package dev.fart.setup

/** Values passed to setup/teardown scripts as `FART_*` environment variables (DESIGN §3.7). */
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
    /** Task info reported by setup, passed back to teardown as `FART_INFO_<KEY>`. */
    val info: Map<String, String> = emptyMap(),
) {
    enum class Event(val value: String) { SETUP("setup"), TEARDOWN("teardown") }

    fun environment(): Map<String, String> = buildMap {
        put("FART_EVENT", event.value)
        put("FART_TASK_ID", taskId)
        put("FART_TASK_NAME", taskName)
        put("FART_TASK_SLUG", taskSlug)
        put("FART_TASK_NUMBER", taskNumber?.toString().orEmpty())
        put("FART_BRANCH", branch)
        put("FART_BASE_BRANCH", baseBranch)
        put("FART_WORKTREE", worktree)
        put("FART_MAIN_CHECKOUT", mainCheckout)
        put("FART_TICKET_ID", ticketId.orEmpty())
        put("FART_TICKET_URL", ticketUrl.orEmpty())
        put("FART_OUTPUT", outputFile)
        if (event == Event.TEARDOWN) info.forEach { (k, v) -> put("FART_INFO_$k", v) }
    }
}

/** Parses `KEY=VALUE` lines a script wrote to `$FART_OUTPUT`. Keys `[A-Z0-9_]+`, single-line values; anything else is ignored. */
object FartOutput {
    private val LINE = Regex("^([A-Z0-9_]+)=(.*)$")

    fun parse(text: String): Map<String, String> = buildMap {
        text.lineSequence()
            .map { it.removeSuffix("\r") }
            .mapNotNull { LINE.matchEntire(it) }
            .forEach { put(it.groupValues[1], it.groupValues[2]) }
    }
}
