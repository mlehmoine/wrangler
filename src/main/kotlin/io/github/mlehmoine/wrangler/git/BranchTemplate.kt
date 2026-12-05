package io.github.mlehmoine.wrangler.git

import io.github.mlehmoine.wrangler.tasks.Slug
import io.github.mlehmoine.wrangler.tasks.TaskNaming

/**
 * Branch name templates (DESIGN §3.3). Tokens: `{slug}`, `{ticketId}`, `{title}`, `{user}`.
 * An empty token is dropped together with its adjoining separator, so the result is never `/foo` or `-foo`.
 */
object BranchTemplate {
    const val DEFAULT = "{user}/{slug}"

    private val TOKEN = Regex("\\{(slug|ticketId|title|user)}")

    fun render(template: String, naming: TaskNaming, gitUserName: String?): String {
        val values = mapOf(
            "slug" to naming.slug,
            "ticketId" to naming.ticketIdToken,
            "title" to naming.titleToken,
            "user" to userToken(gitUserName),
        )
        val raw = TOKEN.replace(template.ifBlank { DEFAULT }) { values[it.groupValues[1]].orEmpty() }
        return GitRefNames.sanitizeBranch(collapseSeparators(raw))
    }

    /** `Jane Doe` → `jane-doe`; blank/null → empty. */
    fun userToken(gitUserName: String?): String = Slug.of(gitUserName.orEmpty(), maxLength = 64)

    private fun collapseSeparators(s: String): String = s
        .replace(Regex("/{2,}"), "/")
        .replace(Regex("[-_.]+/"), "/")
        .replace(Regex("/[-_.]+"), "/")
        .replace(Regex("-{2,}"), "-")
        .trim('/', '-', '_', '.')
}

/** Pure-Kotlin approximation of `git check-ref-format --branch` used to sanitize names before display. */
object GitRefNames {
    private val ILLEGAL_CHARS = Regex("[\\x00-\\x20\\x7f~^:?*\\[\\\\]+")

    fun sanitizeBranch(name: String): String {
        var s = name.replace(ILLEGAL_CHARS, "-").replace("@{", "-")
        while (s.contains("..")) s = s.replace("..", ".")
        val components = s.split('/')
            .map { c ->
                var x = c.trimStart('.')
                while (x.endsWith(".lock")) x = x.removeSuffix(".lock")
                x.trimEnd('.')
            }
            .filter { it.isNotEmpty() }
        s = components.joinToString("/")
        if (s == "@") s = ""
        return s.trim('-')
    }

    fun isValidBranch(name: String): Boolean = name.isNotEmpty() && sanitizeBranch(name) == name && !name.startsWith("-")
}
