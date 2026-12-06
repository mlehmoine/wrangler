package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.util.GitHubErrorReporter
import org.junit.Test
import java.net.URLDecoder
import kotlin.test.assertTrue

/** The IDE's error dialog reports to GitHub through a prefilled new-issue page. */
class GitHubErrorReporterTest {
    private fun body(url: String) = URLDecoder.decode(url.substringAfter("&body="), Charsets.UTF_8)

    @Test fun theIssueCarriesTheErrorAndVersions() {
        val url = GitHubErrorReporter.issueUrl("java.lang.IllegalStateException: boom", "java.lang.IllegalStateException: boom\n\tat a.B.c(B.kt:1)",
            "Clicked Remove", "0.1.0", "IntelliJ IDEA 2026.2 (IU-262.1)", "macOS 26")
        assertTrue(url.startsWith(GitHubErrorReporter.NEW_ISSUE + "?labels=bug&title=java.lang.IllegalStateException%3A%20boom&"), url)
        val body = body(url)
        listOf("Clicked Remove", "**Wrangler** 0.1.0", "IntelliJ IDEA 2026.2 (IU-262.1)", "macOS 26", "at a.B.c(B.kt:1)").forEach {
            assertTrue(it in body, "$it in $body")
        }
    }

    @Test fun aLongStackTraceIsCutToFitTheUrl() {
        val trace = "java.lang.RuntimeException: deep\n" + (1..2000).joinToString("\n") { "\tat pkg.Frame$it.call(Frame.kt:$it)" }
        val url = GitHubErrorReporter.issueUrl("java.lang.RuntimeException: deep", trace, null, "0.1.0", "IDE", "OS")
        assertTrue(url.length <= GitHubErrorReporter.MAX_URL, "${url.length}")
        val body = body(url)
        assertTrue("java.lang.RuntimeException: deep" in body && "Frame1.call" in body && "…" in body)
        assertTrue("Frame2000" !in body)
    }
}
