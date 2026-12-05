package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.ui.chat.PromptHistory
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Up and Down in the message box, as in Claude Code's terminal. */
class PromptHistoryTest {
    private val sent = listOf("fix the build", "run the tests", "run the tests", "commit")
    private val h = PromptHistory()

    @Test fun upGoesBackNewestFirstAndStopsAtTheOldest() {
        assertEquals("commit", h.older(sent, "draft"))
        assertEquals("run the tests", h.older(sent, "commit"))
        // Sent twice in a row: one entry.
        assertEquals("fix the build", h.older(sent, "run the tests"))
        assertNull(h.older(sent, "fix the build"))
    }

    @Test fun downComesBackToWhatYouWereTyping() {
        h.older(sent, "half a thought"); h.older(sent, "commit")
        assertEquals("commit", h.newer(sent))
        assertEquals("half a thought", h.newer(sent))
        assertFalse(h.browsing)
        assertNull(h.newer(sent))
    }

    @Test fun sendingStartsOverFromTheNewest() {
        h.older(sent, ""); h.older(sent, "")
        assertTrue(h.browsing)
        h.reset()
        assertEquals("next", h.older(sent + "next", ""))
    }

    @Test fun nothingSentNothingToRecall() {
        assertNull(h.older(emptyList(), "x"))
        assertFalse(h.browsing)
    }
}
