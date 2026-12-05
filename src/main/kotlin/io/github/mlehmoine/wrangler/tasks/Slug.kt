package io.github.mlehmoine.wrangler.tasks

import java.text.Normalizer

/** Slug rules from DESIGN §3.1: lowercased, kebab-case, ASCII, at most [MAX_LENGTH] chars. */
object Slug {
    const val MAX_LENGTH = 40

    fun of(text: String, maxLength: Int = MAX_LENGTH): String {
        val ascii = Normalizer.normalize(text, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")   // strip combining marks: é → e
            .replace("ß", "ss").replace("æ", "ae").replace("Æ", "ae")
            .replace("ø", "o").replace("Ø", "o").replace("đ", "d").replace("ł", "l")
        val kebab = ascii.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
        return truncate(kebab, maxLength)
    }

    /** Cuts at a word boundary when possible so slugs don't end mid-word. */
    private fun truncate(slug: String, maxLength: Int): String {
        if (slug.length <= maxLength) return slug
        val cut = slug.substring(0, maxLength)
        val lastDash = cut.lastIndexOf('-')
        val result = if (slug[maxLength] == '-' ) cut
        else if (lastDash >= maxLength / 2) cut.substring(0, lastDash)
        else cut
        return result.trim('-')
    }
}
