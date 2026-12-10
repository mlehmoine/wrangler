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
        assertEquals("1 needs attention · 3 working", AttentionSummary.of(listOf(TaskStatus.NEEDS_YOU, TaskStatus.WORKING, TaskStatus.WORKING, TaskStatus.SETTING_UP)))
        assertEquals("2 need attention · 1 stalled · 1 done",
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
        // Credentials in a pasted link never reach the agent; the port stays.
        assertEquals("https://jira.example.com:8443/browse/OPS-1", r.resolve("https://me:secret@jira.example.com:8443/browse/OPS-1")!!.url)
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
        assertTrue(CleanupFlow.eligible(TaskRemover.Check.Clean(true, null), branchMoved = true))
        // Never committed on: "merged" into its base, but not finished.
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.Clean(true, null), branchMoved = false))
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.Clean(false, "not merged"), true))
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.Dirty(emptyList()), true))
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.Missing, true))
        assertFalse(CleanupFlow.eligible(TaskRemover.Check.RecordOnly, true))
        assertFalse(CleanupFlow.eligible(null, true))
    }

    @Test fun cleanupSaysWhyAMergedTaskWasLeftOut() {
        assertEquals("busy", CleanupFlow.skipReason("t", TaskRemover.Check.Clean(true, null), "busy"))
        assertEquals("busy", CleanupFlow.skipReason("t", TaskRemover.Check.Dirty(emptyList()), "busy"))
        assertEquals("'t' has uncommitted changes.", CleanupFlow.skipReason("t", TaskRemover.Check.Dirty(emptyList()), null))
        assertEquals("The worktree folder of 't' is missing.", CleanupFlow.skipReason("t", TaskRemover.Check.Missing, null))
        assertNull(CleanupFlow.skipReason("t", null, null))
    }

    @Test fun idleAgentIsNotBusy() {
        assertFalse(SessionState.Idle.busy)
        assertTrue(SessionState.Working.busy)
        assertTrue(SessionState.AwaitingPermission.busy)
        assertTrue(SessionState.Starting.busy)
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
        // Already there: the file needn't be rewritten. Another inbox's command (or an older one) isn't.
        assertTrue(ClaudeHooks.hasHooks(added, cmd))
        assertFalse(ClaudeHooks.hasHooks(mine, cmd))
        assertFalse(ClaudeHooks.hasHooks(added, ClaudeHooks.command(tmp.root.toPath().resolve("other"))))
        val removed = Json.parseToJsonElement(ClaudeHooks.withoutHooks(added)!!).jsonObject
        assertEquals(Json.parseToJsonElement(mine), removed)
        // A file that held only Wrangler's hooks goes away.
        assertNull(ClaudeHooks.withoutHooks(ClaudeHooks.withHooks(null, cmd)))
    }

    private fun hook(inbox: java.nio.file.Path, input: String, env: Map<String, String> = emptyMap()): Process {
        // Not inherited: tests run from a Wrangler chat (an agent running the build) would otherwise report nothing.
        val p = ProcessBuilder("sh", "-c", ClaudeHooks.command(inbox))
            .also { it.environment().remove(ClaudeHooks.CHAT_ENV); it.environment().putAll(env) }.start()
        p.outputStream.use { it.write(input.toByteArray()) }
        return p
    }

    @Test fun theHookCommandWritesOneFilePerEvent() {
        val inbox = tmp.root.toPath().resolve("it's here/hooks")
        Files.createDirectories(inbox)
        fun run(input: String) = hook(inbox, input).let { assertTrue(it.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, it.exitValue()) }
        run("""{"hook_event_name": "UserPromptSubmit",
            "session_id": "abc", "prompt": "line one\nline two"}""")
        Thread.sleep(20)   // file times order the events
        run("""{"hook_event_name":"Stop","session_id":"abc"}""" + "\n")
        val events = ClaudeHooks.drain(inbox)
        assertEquals(2, events.size)
        val s = ObservedState.of(events)
        assertEquals(SessionState.Idle, s.state)
        assertEquals("abc", s.sessionId)
        assertTrue(s.lastTurnEndedAt!! > 0)
        // Read events are gone.
        assertEquals(emptyList(), ClaudeHooks.drain(inbox))
    }

    /** Parallel tool calls run their hooks at the same time: no event may be lost or mixed with another. */
    @Test fun concurrentHooksDontMixTheirEvents() {
        val inbox = tmp.root.toPath().resolve("hooks")
        Files.createDirectories(inbox)
        val big = "x".repeat(200_000)
        val procs = (1..8).map { i -> hook(inbox, """{"hook_event_name":"PostToolUse","tool_name":"Read","n":$i,"tool_response":"$big"}""") }
        procs.forEach { assertTrue(it.waitFor(20, TimeUnit.SECONDS)) }
        val events = ClaudeHooks.drain(inbox)
        assertEquals(8, events.size)
        assertEquals((1..8).toSet(), events.map { Json.parseToJsonElement(it.first).jsonObject["n"].toString().toInt() }.toSet())
    }

    /** Claude Code that Wrangler runs in a chat reads the same settings: its hooks must not report to observed mode. */
    @Test fun chatSessionsDontReport() {
        val inbox = tmp.root.toPath().resolve("hooks")
        Files.createDirectories(inbox)
        // More than a pipe holds: the hook must still read it all (writing it would fail otherwise).
        val big = """{"hook_event_name":"PostToolUse","tool_response":"${"x".repeat(300_000)}"}"""
        val p = hook(inbox, big, mapOf(ClaudeHooks.CHAT_ENV to "1"))
        assertTrue(p.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, p.exitValue())
        assertEquals(emptyList(), ClaudeHooks.drain(inbox))
    }

    /** No inbox (the task was removed while Claude Code ran): the hook reads its input and succeeds anyway. */
    @Test fun aMissingInboxIsNotAnError() {
        val p = hook(tmp.root.toPath().resolve("gone/hooks"), """{"hook_event_name":"Stop","x":"${"y".repeat(300_000)}"}""")
        assertTrue(p.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, p.exitValue())
    }

    @Test fun foldsHookEventsIntoStatus() {
        var s = ObservedState()
        s = s.add("""{"hook_event_name":"SessionStart","session_id":"x","transcript_path":"/tmp/x.jsonl"}""", 1000)
        assertEquals(SessionState.Idle, s.state)
        s = s.add("""{"hook_event_name":"UserPromptSubmit"}""", 2000)
        assertEquals(SessionState.Working, s.state)
        assertEquals(2000, s.turnStartedAt)
        s = s.add("""{"hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"./gradlew test\necho done"}}""", 3000)
        assertEquals("Running ./gradlew test", s.activity)
        s = s.add("""{"hook_event_name":"PreToolUse","tool_name":"TodoWrite","tool_input":{"todos":[
            {"content":"Write it","status":"completed"},{"content":"Test it","status":"in_progress"},{"content":"Ship it","status":"pending"}]}}""", 4000)
        assertEquals(1, s.plan!!.done); assertEquals(3, s.plan!!.total); assertEquals("Test it", s.plan!!.current)
        s = s.add("""{"hook_event_name":"Notification","notification_type":"permission_prompt","message":"Claude needs your permission to use Bash"}""", 5000)
        assertEquals(SessionState.AwaitingPermission, s.state)
        assertEquals(TaskStatus.NEEDS_YOU, TaskStatus.of(task(), null, s.toStatus(null, false)))
        // Other notifications (a sign-in succeeded) aren't something for you to do.
        assertEquals(SessionState.AwaitingPermission, s.add("""{"hook_event_name":"Notification","notification_type":"auth_success"}""", 5500).state)
        s = s.add("""{"hook_event_name":"PostToolUse","tool_name":"Bash"}""", 6000)
        assertEquals(SessionState.Working, s.state)
        s = s.add("not json", 6500).add("""{"hook_event_name":"Stop"}""", 7000)
        assertEquals(SessionState.Idle, s.state)
        assertEquals(7000, s.lastTurnEndedAt)
        assertEquals("/tmp/x.jsonl", s.transcriptPath)
        s = s.add("""{"hook_event_name":"Notification","notification_type":"idle_prompt","message":"Claude is waiting for your input"}""", 8000)
        assertEquals(SessionState.Idle, s.state)
        s = s.add("""{"hook_event_name":"SessionEnd","reason":"exit"}""", 9000)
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
