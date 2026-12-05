package io.github.mlehmoine.wrangler

import io.github.mlehmoine.wrangler.agents.AgentStatus
import io.github.mlehmoine.wrangler.agents.EndReason
import io.github.mlehmoine.wrangler.agents.PlanItem
import io.github.mlehmoine.wrangler.agents.PlanProgress
import io.github.mlehmoine.wrangler.agents.SessionManager
import io.github.mlehmoine.wrangler.agents.SessionState
import io.github.mlehmoine.wrangler.git.AheadBehind
import io.github.mlehmoine.wrangler.git.StatusEntry
import io.github.mlehmoine.wrangler.git.WorkingTreeStatus
import io.github.mlehmoine.wrangler.tasks.WranglerModel
import io.github.mlehmoine.wrangler.tasks.SetupState
import io.github.mlehmoine.wrangler.tasks.TaskGitInfo
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.ui.DetailLine.Kind
import io.github.mlehmoine.wrangler.ui.TaskDetails
import org.junit.Test
import kotlin.test.assertEquals

class TaskDetailsTest {
    private val now = 1_000_000_000L
    private val task = TaskRecord().apply {
        id = "t"; name = "Fix login"; branch = "jane/fix-login"; baseBranch = "main"; sessionIds += "s1"; lastRead = now - 600_000
    }

    private fun lines(agent: AgentStatus?, git: TaskGitInfo? = null, t: TaskRecord = task) = TaskDetails.lines(
        t, WranglerModel(tasks = listOf(t), agents = listOfNotNull(agent?.let { t.id to it }).toMap(), git = listOfNotNull(git?.let { t.id to it }).toMap()), now,
    ).map { it.kind to it.text }

    @Test fun workingShowsWhatItIsDoingAndForHowLong() {
        val l = lines(AgentStatus(SessionState.Working, "Running ls", turnStartedAt = now - 75_000,
            plan = PlanProgress(1, 3, "Write the test")))
        assertEquals(listOf(Kind.AGENT to "Running ls · 1m 15s", Kind.PLAN to "Plan 1/3 · Write the test"), l)
    }

    @Test fun waitingForApprovalSaysOnWhat() {
        assertEquals(Kind.WAITING to "Waiting for your approval: Edit hello.txt",
            lines(AgentStatus(SessionState.AwaitingPermission, "Waiting for you: Edit hello.txt")).first())
    }

    @Test fun finishedUnreadShowsItsLastReply() {
        val l = lines(AgentStatus(SessionState.Idle, lastTurnEndedAt = now - 120_000, lastReply = "Should I also update the docs?"))
        assertEquals(listOf(
            Kind.WAITING to "Finished 2m ago: waiting for your reply (unread)",
            Kind.REPLY to "“Should I also update the docs?”",
        ), l)
    }

    @Test fun readAndIdleWaitsForTheNextMessage() {
        val read = TaskRecord().apply { id = "t"; name = "x"; branch = "b"; sessionIds += "s"; lastRead = now }
        assertEquals(Kind.WAITING to "Waiting for your next message · last turn 5m ago",
            lines(AgentStatus(SessionState.Idle, lastTurnEndedAt = now - 300_000), t = read).first())
    }

    @Test fun failuresAndSetupSayWhatToDo() {
        assertEquals(Kind.WAITING to "Agent failed: npx not found. Send a message to restart it.",
            lines(AgentStatus(SessionState.Ended(EndReason.FAILED, null), error = "npx not found")).first())
        val failedSetup = TaskRecord().apply { id = "t"; name = "x"; setup = SetupState.FAILED }
        assertEquals(Kind.WAITING to "Setup failed: see Show Setup Log, or Retry Setup", lines(null, t = failedSetup).first())
        assertEquals(Kind.AGENT to "Agent not running. Send a message to resume.", lines(null).first())
    }

    @Test fun gitStateAndWarnings() {
        val git = TaskGitInfo(
            WorkingTreeStatus(listOf(StatusEntry('M', ' ', "a.kt"), StatusEntry('?', '?', "b.kt"))),
            AheadBehind(ahead = 2, behind = 1),
            listOf("Branch changed: jane/fix-login → other"),
        )
        assertEquals(listOf(
            Kind.GIT to "jane/fix-login · 2 uncommitted · 2 ahead · 1 behind main",
            Kind.WARNING to "Branch changed: jane/fix-login → other",
        ), lines(null, git).drop(1))
        assertEquals(Kind.GIT to "jane/fix-login · clean", lines(null, TaskGitInfo(WorkingTreeStatus(emptyList()))).last())
    }

    @Test fun planProgressAndReplyLine() {
        assertEquals(PlanProgress(1, 3, "two"), SessionManager.planProgress(listOf(
            PlanItem("one", "completed"), PlanItem("two", "in_progress"), PlanItem("three", "pending"))))
        assertEquals(PlanProgress(0, 2, "a"), SessionManager.planProgress(listOf(PlanItem("a", "pending"), PlanItem("b", "pending"))))
        assertEquals(null, SessionManager.planProgress(emptyList()))

        assertEquals("Should I also update `the` docs?".replace("`", ""),
            SessionManager.lastReplyLine("Done. I fixed it.\n\n```kotlin\nval x = 1\n```\n\n**Should** I also update `the` docs?\nMore."))
        assertEquals("Created hello_world.txt", SessionManager.lastReplyLine("## Created hello_world.txt"))
        assertEquals(140, SessionManager.lastReplyLine("x".repeat(500))!!.length)
    }
}
