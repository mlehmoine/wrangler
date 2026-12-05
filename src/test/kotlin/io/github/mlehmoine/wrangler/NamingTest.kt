package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.git.BranchTemplate
import io.github.mlehmoine.wrangler.git.GitRefNames
import io.github.mlehmoine.wrangler.tasks.Slug
import io.github.mlehmoine.wrangler.tasks.TaskNaming
import io.github.mlehmoine.wrangler.tasks.TaskNumbers
import io.github.mlehmoine.wrangler.tickets.LinearTicketResolver
import io.github.mlehmoine.wrangler.tickets.TicketResolver
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NamingTest {
    @Test fun slugBasics() {
        assertEquals("fix-login-redirect", Slug.of("Fix login redirect"))
        assertEquals("cafe-creme-strasse", Slug.of("  Café crème — Straße!! "))
        assertEquals("", Slug.of("!!!"))
    }

    @Test fun slugTruncatesAtWordBoundary() {
        val s = Slug.of("Refactor the invoice totals calculation to use big decimals everywhere")
        assertTrue(s.length <= 40, s)
        assertEquals("refactor-the-invoice-totals-calculation", s)
    }

    @Test fun linearUrl() {
        val t = LinearTicketResolver().resolve("https://linear.app/acme/issue/ENG-123/fix-login-redirect")!!
        assertEquals("ENG-123", t.id)
        assertEquals("Fix login redirect", t.title)
        val bare = LinearTicketResolver().resolve("https://linear.app/acme/issue/eng-7")!!
        assertEquals("ENG-7", bare.id)
        assertEquals("", bare.title)
        assertNull(LinearTicketResolver().resolve("Fix login redirect"))
        // Encoded characters stay encoded in the URL handed on to the agent and scripts, and never reach the title raw.
        val odd = LinearTicketResolver().resolve("https://linear.app/acme/issue/ENG-9/fix%0Alogin")!!
        assertEquals("https://linear.app/acme/issue/ENG-9/fix%0Alogin", odd.url)
        assertEquals("Fixlogin", odd.title)
        assertNull(LinearTicketResolver().resolve("https://example.com/acme/issue/ENG-1/x"))
        // As Linear shares them: team keys with digits, a link to a comment, a long title's slug cut short.
        val shared = LinearTicketResolver().resolve("https://linear.app/acme/issue/QA2-1130/add-csv-export-to-the-reports-page-so-finance-can-check-the#comment-1a2b3c")!!
        assertEquals("QA2-1130", shared.id)
        assertEquals("Add csv export to the reports page so finance can check the", shared.title)
        assertEquals("https://linear.app/acme/issue/QA2-1130/add-csv-export-to-the-reports-page-so-finance-can-check-the", shared.url)
    }

    @Test fun namingFromTicket() {
        val ticket = TicketResolver.resolveAny("https://linear.app/acme/issue/ENG-123/fix-login-redirect", listOf(LinearTicketResolver()))
        val n = TaskNaming.derive("ignored", ticket)
        assertEquals("ENG-123 Fix login redirect", n.name)
        assertEquals("eng-123-fix-login-redirect", n.slug)
        assertEquals("jane-doe/eng-123-fix-login-redirect", BranchTemplate.render("{user}/{slug}", n, "Jane Doe"))
        assertEquals("eng-123/fix-login-redirect", BranchTemplate.render("{ticketId}/{title}", n, null))
    }

    @Test fun emptyTokensDropSeparators() {
        val n = TaskNaming.derive("Fix login redirect", null)
        assertEquals("fix-login-redirect", BranchTemplate.render("{user}/{slug}", n, null))
        assertEquals("fix-login-redirect", BranchTemplate.render("{ticketId}-{title}", n, ""))
        assertEquals("jdoe/fix-login-redirect", BranchTemplate.render("{user}/{ticketId}-{title}", n, "jdoe"))
    }

    @Test fun refSanitizing() {
        assertEquals("a/b.c", GitRefNames.sanitizeBranch("a/..b..c."))
        assertEquals("feature/x", GitRefNames.sanitizeBranch("feature/x.lock"))
        assertEquals("a-b", GitRefNames.sanitizeBranch("a b"))
        assertTrue(GitRefNames.isValidBranch("jdoe/eng-1-x"))
    }

    @Test fun taskNumbersReuseGaps() {
        assertEquals(1, TaskNumbers.next(emptyList()))
        assertEquals(2, TaskNumbers.next(listOf(1, 3)))
        assertEquals(4, TaskNumbers.next(listOf(1, 2, 3)))
    }
}
