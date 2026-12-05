package io.github.mlehmoine.wrangler.tickets

import java.net.URI

/**
 * GitHub issue URLs, offline: `https://github.com/acme/shop/issues/42` → `shop#42`. The URL has no title, so the task
 * is named by the id alone unless you add a title after the URL.
 */
class GitHubIssueResolver : TicketResolver {
    override fun resolve(input: String): Ticket? {
        val uri = runCatching { URI(input.trim()) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https") || uri.host?.lowercase() !in setOf("github.com", "www.github.com")) return null
        val parts = (uri.rawPath ?: "").split('/').filter { it.isNotEmpty() }
        if (parts.size < 4 || parts[2] != "issues") return null
        val (owner, repo, _, number) = parts
        if (!NAME.matches(owner) || !NAME.matches(repo) || !NUMBER.matches(number)) return null
        return Ticket("$repo#$number", "", "https://github.com/$owner/$repo/issues/$number")
    }

    private companion object {
        val NAME = Regex("[A-Za-z0-9._-]+")
        val NUMBER = Regex("[0-9]+")
    }
}
