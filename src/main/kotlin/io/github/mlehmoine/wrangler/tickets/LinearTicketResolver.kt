package io.github.mlehmoine.wrangler.tickets

import java.net.URI

/**
 * Parses Linear issue URLs without any API call:
 * `https://linear.app/<workspace>/issue/ENG-123/fix-login-redirect` → `ENG-123`, "Fix login redirect".
 *
 * Checked against Linear's own issue URLs (`url` in its API): `https://linear.app/<workspace>/issue/<ID>/<slug>`, where
 * the slug is the title lowercased, without punctuation, and cut to about 60 characters, so a long title comes back
 * shortened. The slug is optional; without it the title is empty. A comment link's `#comment-…` is dropped.
 */
class LinearTicketResolver : TicketResolver {
    override fun resolve(input: String): Ticket? {
        val uri = runCatching { URI(input.trim()) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https")) return null
        val host = uri.host?.lowercase() ?: return null
        if (host != "linear.app" && !host.endsWith(".linear.app")) return null

        // Raw (still percent-encoded) parts: the URL is passed on to the agent and to scripts, so `%0A` must stay `%0A`.
        val parts = (uri.rawPath ?: "").split('/').filter { it.isNotEmpty() }
        val issueIdx = parts.indexOf("issue")
        if (issueIdx < 0 || issueIdx + 1 >= parts.size) return null
        val id = parts[issueIdx + 1].uppercase()
        if (!ID.matches(id)) return null

        val title = parts.getOrNull(issueIdx + 2)
            ?.let { runCatching { java.net.URLDecoder.decode(it, Charsets.UTF_8) }.getOrDefault(it) }
            ?.filterNot { it.isISOControl() }
            ?.split('-')
            ?.filter { it.isNotEmpty() }
            ?.joinToString(" ")
            ?.replaceFirstChar { it.uppercase() }
            .orEmpty()
        val canonical = "https://linear.app/" + parts.take(issueIdx + 3).joinToString("/")
        return Ticket(id, title, canonical)
    }

    private companion object {
        val ID = Regex("[A-Z][A-Z0-9]*-[0-9]+")
    }
}
