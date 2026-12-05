package io.github.mlehmoine.wrangler.tickets

import java.net.URI
import java.net.URLDecoder

/**
 * Jira issue URLs, offline: `https://acme.atlassian.net/browse/ENG-123` (Cloud or your own server), or a board or
 * search link with `selectedIssue=ENG-123` on Atlassian Cloud. The URL has no title, so the task is named by the key
 * alone unless you add a title after the URL.
 */
class JiraIssueResolver : TicketResolver {
    override fun resolve(input: String): Ticket? {
        val uri = runCatching { URI(input.trim()) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https")) return null
        val host = uri.host?.lowercase() ?: return null
        val parts = (uri.rawPath ?: "").split('/').filter { it.isNotEmpty() }
        val browse = parts.indexOf("browse")
        val key = when {
            browse >= 0 && browse == parts.size - 2 -> parts[browse + 1]
            host.endsWith(".atlassian.net") -> query(uri, "selectedIssue")
            else -> null
        }?.uppercase()?.takeIf { KEY.matches(it) } ?: return null
        // Host and port only: a pasted link may carry credentials (user:token@), which must not reach the agent.
        val base = "${uri.scheme}://${uri.host}" + (if (uri.port >= 0) ":${uri.port}" else "") + if (browse >= 0) parts.take(browse).joinToString("") { "/$it" } else ""
        return Ticket(key, "", "$base/browse/$key")
    }

    private fun query(uri: URI, name: String): String? = uri.rawQuery?.split('&')
        ?.firstOrNull { it.substringBefore('=') == name }?.substringAfter('=', "")
        ?.let { runCatching { URLDecoder.decode(it, Charsets.UTF_8) }.getOrNull() }

    private companion object {
        val KEY = Regex("[A-Z][A-Z0-9_]*-[0-9]+")
    }
}
