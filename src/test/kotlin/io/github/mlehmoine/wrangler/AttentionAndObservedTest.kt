package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AgentStatus
import io.github.mlehmoine.wrangler.agents.ClaudeHooks
import io.github.mlehmoine.wrangler.agents.ObservedState
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.agents.EndReason
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.tasks.TaskRemover
import io.github.mlehmoine.wrangler.tasks.TaskStatus
import io.github.mlehmoine.wrangler.tickets.GitHubIssueResolver
import io.github.mlehmoine.wrangler.tickets.JiraIssueResolver
import io.github.mlehmoine.wrangler.tickets.LinearTicketResolver
import io.github.mlehmoine.wrangler.tickets.TicketResolver
import io.github.mlehmoine.wrangler.ui.AttentionNotifier
import io.github.mlehmoine.wrangler.ui.AttentionSummary
import io.github.mlehmoine.wrangler.ui.CleanupFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttentionAndObservedTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun task(id: String = "t") = TaskRecord().apply { this.id = id; name = id; sessionIds += "s" }

    // ---- M3: stalled, attention, status bar ----

    @Test fun stalledIsItsOwnStatus() {
        val working = AgentStatus(SessionState.Working)
        assertEquals(TaskStatus.WORKING, TaskStatus.of(task(), null, working))
        assertEquals(TaskStatus.STALLED, TaskStatus.of(task(), null, working.copy(stalled = true)))
        // Waiting on you is never "stalled".
        assertEquals(TaskStatus.NEEDS_YOU, TaskStatus.of(task(), null, AgentStatus(SessionState.AwaitingPermission, stalled = true)))
    }

    @Test fun notifiesOnlyOnEnteringAnAttentionStatus() {
        val before = mapOf("a" to TaskStatus.WORKING, "b" to TaskStatus.NEEDS_YOU, "c" to TaskStatus.WORKING)
        val after = mapOf("a" to TaskStatus.DONE_UNREAD, "b" to TaskStatus.NEEDS_YOU, "c" to TaskStatus.IDLE, "d" to TaskStatus.NEEDS_YOU)
        // a finished; b already needed you; c went idle while you watched; d is new.
        assertEquals(listOf("a" to TaskStatus.DONE_UNREAD), AttentionNotifier.transitions(before, after))
        // Nothing at startup.
        assertEquals(emptyList(), AttentionNotifier.transitions(null, after))
        assertEquals(listOf("a" to TaskStatus.STALLED), AttentionNotifier.transitions(before, before + ("a" to TaskStatus.STALLED)))
    }

    @Test fun statusBarSummary() {
        assertNull(AttentionSummary.of(listOf(TaskStatus.IDLE, TaskStatus.NO_AGENT)))
        assertEquals("1 needs you · 3 working", AttentionSummary.of(listOf(TaskStatus.NEEDS_YOU, TaskStatus.WORKING, TaskStatus.WORKING, TaskStatus.SETTING_UP)))
        assertEquals("2 need you · 1 stalled · 1 done",
            AttentionSummary.of(listOf(TaskStatus.NEEDS_YOU, TaskStatus.NEEDS_YOU, TaskStatus.STALLED, TaskStatus.DONE_UNREAD)))
    }

    // ---- M4: ticket resolvers, cleanup ----

    @Test fun gitHubIssues() {
        val t = GitHubIssueResolver().resolve("https://github.com/acme/shop/issues/42#issuecomment-1")!!
        assertEquals("shop#42", t.id)
        assertEquals("https://github.com/acme/shop/issues/42", t.url)
        assertNull(GitHubIssueResolver().resolve("https://github.com/acme/shop/pull/42"))
        assertNull(GitHubIssueResolver().resolve("https://gitlab.com/acme/shop/issues/42"))
        assertNull(GitHubIssueResolver().resolve("https://github.com/acme/shop/issues/new"))
    }

    @Test fun jiraIssues() {
        val r = JiraIssueResolver()
        assertEquals("ENG-123", r.resolve("https://acme.atlassian.net/browse/ENG-123")!!.id)
        val board = r.resolve("https://acme.atlassian.net/jira/software/projects/ENG/boards/1?selectedIssue=ENG-7")!!
        assertEquals("ENG-7", board.id)
        assertEquals("https://acme.atlassian.net/browse/ENG-7", board.url)
        val server = r.resolve("https://jira.example.com/jira/browse/ops-12")!!
        assertEquals("OPS-12", server.id)
        assertEquals("https://jira.example.com/jira/browse/OPS-12", server.url)
        assertNull(r.resolve("https://example.com/browse/not-an-issue"))
        assertNull(r.resolve("https://example.com/ENG-1"))
    }

    @Test fun aTitleAfterTheUrl() {
        val all = listOf(LinearTicketResolver(), GitHubIssueResolver(), JiraIssueResolver())
        val t = TicketResolver.resolveAny("  https://github.com/acme/shop/issues/42   Fix the  cart ", all)!!
        assertEquals("shop#42", t.id)
        assertEquals("Fix the cart", t.title)
        assertEquals("Fix login redirect", TicketResolver.resolveAny("https://linear.app/a/issue/ENG-1/fix-login-redirect", all)!!.title)
        assertEquals("Better title", TicketResolver.resolveAny("https://linear.app/a/issue/ENG-1/fix-login-redirect Better title", all)!!.title)
        assertNull(TicketResolver.resolveAny("Fix the cart", all))
    }

    @Test fun cleanupTakesOnlyCleanMergedWorktrees() {
        assertTrue(CleanupFlow.eligible(TaskRemover.Check.Clean(true, null)))
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.Clean(false, "not merged")))
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.Dirty(emptyList())))
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.Missing))
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.RecordOnly))
        assertFalse(CleanupFlow.eligible(null))
    }

    // ---- M4: observed mode ----

    @Test fun hooksKeepYourSettings() {
        val mine = """{"permissions": {"allow": ["Bash(ls)"]}, "hooks": {"Stop": [{"hooks": [{"type": "command", "command": "say done"}]}]}}"""
        val cmd = ClaudeHooks.command(tmp.root.toPath().resolve("inbox.jsonl"))
        val added = ClaudeHooks.withHooks(mine, cmd)
        val json = Json.parseToJsonElement(added).jsonObject
        assertEquals(ClaudeHooks.EVENTS.toSet(), json["hooks"]!!.jsonObject.keys)
        assertEquals(2, json["hooks"]!!.jsonObject["Stop"]!!.jsonArray.size)
        // Adding twice doesn't duplicate.
        assertEquals(added, ClaudeHooks.withHooks(added, cmd))
        val removed = Json.parseToJsonElement(ClaudeHooks.withoutHooks(added)!!).jsonObject
        assertEquals(Json.parseToJsonElement(mine), removed)
        // A file that held only Wrangler's hooks goes away.
        assertNull(ClaudeHooks.withoutHooks(ClaudeHooks.withHooks(null, cmd)))
    }

    @Test fun theHookCommandWritesOneLinePerEvent() {
        val inbox = tmp.root.toPath().resolve("it's here/inbox.jsonl")
        Files.createDirectories(inbox.parent)
        fun hook(input: String) {
            val p = ProcessBuilder("sh", "-c", ClaudeHooks.command(inbox)).start()
            p.outputStream.use { it.write(input.toByteArray()) }
            assertTrue(p.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, p.exitValue())
        }
        hook("""{"hook_event_name": "UserPromptSubmit",
            "session_id": "abc", "prompt": "line one\nline two"}""")
        hook("""{"hook_event_name":"Stop","session_id":"abc"}""" + "\n")
        val lines = Files.readAllLines(inbox)
        assertEquals(2, lines.size)
        val s = ObservedState.of(lines.asSequence())
        assertEquals(SessionState.Idle, s.state)
        assertEquals("abc", s.sessionId)
        assertTrue(s.lastTurnEndedAt!! > 0)
    }

    private fun line(t: Long, json: String) = """{"wrangler_t":$t,"e":$json}"""

    @Test fun foldsHookEventsIntoStatus() {
        var s = ObservedState()
        s = s.add(line(1, """{"hook_event_name":"SessionStart","session_id":"x","transcript_path":"/tmp/x.jsonl"}"""))
        assertEquals(SessionState.Idle, s.state)
        s = s.add(line(2, """{"hook_event_name":"UserPromptSubmit"}"""))
        assertEquals(SessionState.Working, s.state)
        assertEquals(2000, s.turnStartedAt)
        s = s.add(line(3, """{"hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"./gradlew test\necho done"}}"""))
        assertEquals("Running ./gradlew test", s.activity)
        s = s.add(line(4, """{"hook_event_name":"PreToolUse","tool_name":"TodoWrite","tool_input":{"todos":[
            {"content":"Write it","status":"completed"},{"content":"Test it","status":"in_progress"},{"content":"Ship it","status":"pending"}]}}"""))
        assertEquals(1, s.plan!!.done); assertEquals(3, s.plan!!.total); assertEquals("Test it", s.plan!!.current)
        s = s.add(line(5, """{"hook_event_name":"Notification","notification_type":"permission_prompt","message":"Claude needs your permission to use Bash"}"""))
        assertEquals(SessionState.AwaitingPermission, s.state)
        assertEquals(TaskStatus.NEEDS_YOU, TaskStatus.of(task(), null, s.toStatus(null, false)))
        s = s.add(line(6, """{"hook_event_name":"PostToolUse","tool_name":"Bash"}"""))
        assertEquals(SessionState.Working, s.state)
        s = s.add("not json").add(line(7, """{"hook_event_name":"Stop"}"""))
        assertEquals(SessionState.Idle, s.state)
        assertEquals(7000, s.lastTurnEndedAt)
        assertEquals("/tmp/x.jsonl", s.transcriptPath)
        s = s.add(line(8, """{"hook_event_name":"Notification","notification_type":"idle_prompt","message":"Claude is waiting for your input"}"""))
        assertEquals(SessionState.Idle, s.state)
        s = s.add(line(9, """{"hook_event_name":"SessionEnd","reason":"exit"}"""))
        assertEquals(SessionState.Ended(EndReason.EXITED, null), s.state)
    }

    @Test fun lastReplyFromTheTranscript() {
        val transcript = tmp.newFile("t.jsonl").toPath()
        Files.writeString(transcript, listOf(
            """{"type":"user","message":{"role":"user","content":"hi"}}""",
            """{"type":"assistant","message":{"content":[{"type":"text","text":"First answer."}]}}""",
            """{"type":"assistant","message":{"content":[{"type":"tool_use","name":"Bash","input":{}}]}}""",
            """{"type":"assistant","message":{"content":[{"type":"text","text":"Done.\n\nShould I push the branch?"}]}}""",
            """{"type":"system","subtype":"stop_hook_summary"}""",
        ).joinToString("\n") + "\n")
        assertEquals("Should I push the branch?", ObservedState.lastReply(transcript))
        assertNull(ObservedState.lastReply(tmp.root.toPath().resolve("missing.jsonl")))
    }
}
