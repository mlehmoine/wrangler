package io.github.mlehmoine.wrangler.ui.chat

/**
 * Up and Down in the message box step through the prompts sent in this chat, newest first, as in Claude Code's
 * terminal. Leaving the newest goes back to what you were typing. Pure, for tests.
 */
class PromptHistory {
    /** How far back you are: 0 is what you were typing, 1 the last prompt sent. */
    private var depth = 0
    private var draft = ""

    /** The prompt before the one shown, or null at the oldest; [current] is the box's text. */
    fun older(sent: List<String>, current: String): String? {
        val entries = entries(sent)
        if (depth >= entries.size) return null
        if (depth == 0) draft = current
        depth++
        return entries[entries.size - depth]
    }

    /** The prompt after the one shown, or what you were typing; null when that's already shown. */
    fun newer(sent: List<String>): String? {
        if (depth == 0) return null
        depth--
        val entries = entries(sent)
        return if (depth == 0) draft else entries.getOrNull(entries.size - depth) ?: draft.also { depth = 0 }
    }

    /** Whether a recalled prompt is shown. */
    val browsing get() = depth > 0

    /** Back to what you're typing, as after sending. */
    fun reset() { depth = 0; draft = "" }

    /** A prompt sent twice in a row is one entry. */
    private fun entries(sent: List<String>) = sent.filterIndexed { i, s -> s.isNotBlank() && (i == 0 || sent[i - 1] != s) }

    companion object {
        fun sent(items: List<ChatItem>) = items.filterIsInstance<ChatItem.UserMsg>().map { it.text }
    }
}
