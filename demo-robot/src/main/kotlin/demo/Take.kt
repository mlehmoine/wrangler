package demo

import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The recording take from wrangler-demo's RECORDING.md, scene by scene. Each scene can run on its own
 * (`scene <n>`), so a take that goes wrong can pick up where it left off.
 *
 * Lines marked 📷 are the stills: their times go in RECORDING.md's timestamp log.
 */
class Take(private val w: Wrangler, private val demo: Path) {

    private fun issue(n: Int, title: String) = "https://github.com/mlehmoine/wrangler-demo/issues/$n $title"

    private fun hold(d: Duration, still: String? = null) {
        if (still != null) log("📷 $still: hold ${d.inWholeSeconds}s")
        w.pause(d)
    }

    /** [hold], with every notification cleared first and any new one cleared within a second: for stills they'd cover. */
    private fun holdClear(d: Duration, still: String) {
        val lifetime = w.notificationLifetime
        w.notificationLifetime = Duration.ZERO
        try {
            w.tidyNotifications()
            hold(d, still)
        } finally {
            w.notificationLifetime = lifetime
        }
    }

    private fun startTask(n: Int, title: String, mode: String, prompt: String?, newTaskStill: String? = null) {
        log("New Task: #$n $title")
        w.newTask(issue(n, title), hold = if (newTaskStill != null) 3.seconds else 1.seconds)
        if (newTaskStill != null) log("📷 $newTaskStill (the 3 s before Create Task)")
        w.waitForSetup("$n")
        if (prompt == null) return
        w.setMode("$n", mode)
        hold(1.seconds)
        w.send("$n", prompt)
        log("#$n: prompt sent ($mode)")
    }

    /**
     * Whether task [n] has finished its turn. Fails at once if it's waiting for permission: only #3 (Manual) is meant
     * to ask, so a request from another task (a command or tool the allowlist doesn't cover) would stall the take.
     */
    private fun finished(n: Int): Boolean {
        val status = w.status("$n")
        if (status == "NEEDS_YOU" && n != 3) {
            val asking = runCatching { w.text("return pendingPermission(${jsString("$n")})") }.getOrDefault("")
            error("#$n is waiting for permission${if (asking.isNotBlank()) ": $asking" else ""}. Answer it in its chat, " +
                "and allow that command or tool in the demo's .claude/settings.json so it doesn't ask again")
        }
        return status in setOf("DONE_UNREAD", "IDLE")
    }

    val scenes: Map<Int, Pair<String, () -> Unit>> = linkedMapOf(
        1 to ("Empty start" to {
            w.showToolWindow("Wrangler")
            hold(5.seconds)
        }),
        2 to ("First task from an issue (#1)" to {
            startTask(
                1, "Items expiring today", "Accept edits",
                "Fix this issue: read it with `gh issue view`, add a test, smoke-test `/items/expiring`, and commit.",
                newTaskStill = "S2 New Task dialog",
            )
            log("📷 S7a setup card is on screen now (port visible)")
            hold(8.seconds)
        }),
        3 to ("Second task, working (#2)" to {
            startTask(
                2, "Cookable recipes and units", "Accept edits",
                "Fix this issue (`gh issue view`). Add tests, smoke-test `/recipes/cookable`, and commit.",
            )
            hold(8.seconds)
        }),
        4 to ("Third task, with sub-agents (#5)" to {
            startTask(
                5, "Shopping list", "Accept edits",
                "Implement this issue (`gh issue view`). Use two sub-agents first: one to study `PantryRepository` and " +
                    "`Quantity`, one to study the routes and tests. Then implement, add tests, smoke-test " +
                    "`/recipes/3/shopping-list`, and commit.",
            )
            w.waitUntil("#5's two sub-agents to start", 3.minutes) { w.subagentCalls("5").size >= 2 }
            // The still is the sub-agents' own tool calls, which show inside their cards: open those, and fold the
            // setup card's Gradle log, which otherwise fills half the chat.
            w.setCardsExpanded("5", ", Setup, ", expanded = false)
            log("… waiting for both of #5's sub-agents to make a few tool calls")
            val deadline = kotlin.time.TimeSource.Monotonic.markNow() + 2.minutes
            while (true) {
                val calls = runCatching { w.subagentCalls("5") }.getOrDefault(emptyList())
                if (calls.size >= 2 && calls.all { it >= 3 }) break
                if (deadline.hasPassedNow()) { log("⚠ #5's sub-agents made only $calls tool calls; taking the still anyway"); break }
                w.pause(2.seconds)
            }
            runCatching { w.setCardsExpanded("5", ", Sub-agent, ", expanded = true) }
            w.scrollChatTo("5", ", Sub-agent, ", oldest = true)
            hold(10.seconds, still = "S6 sub-agents")
        }),
        5 to ("A task that needs you (#3)" to {
            startTask(3, "Validate new items", "Manual", "Fix this issue (`gh issue view`). Add tests, smoke-test it, and commit.")
            w.openChat("2") // look away, so the notification is what tells you
            w.tidyNotifications()
            w.notificationLifetime = null // this still is the notification
            try {
                w.waitUntil("#3 to need attention", 5.minutes) { w.status("3") == "NEEDS_YOU" }
                hold(6.seconds, still = "S5 needs attention (notification and status bar)")
            } finally {
                w.notificationLifetime = 8.seconds
            }
        }),
        6 to ("A stalled task (#4)" to {
            // Start #4 once #1 is done, so the hero shot (about 90 s later) has a done task too.
            runCatching { w.waitUntil("#1 to finish before starting #4", 8.minutes) { finished(1) } }
                .onFailure { if (w.status("1") == "NEEDS_YOU") throw it else log("#1 is still working; starting #4 anyway") }
            startTask(
                4, "Search and pagination", "Accept edits",
                "First run `scripts/integration-tests.sh` in the foreground (not in the background) and wait for it: it " +
                    "takes about 100 seconds and prints nothing until it finishes. Then implement this issue (`gh issue view`).",
            )
            w.openChat("2")
        }),
        7 to ("The hero shot" to {
            w.waitUntil("#4 to show Stalled", 4.minutes, every = 1.seconds) { w.status("4") == "STALLED" }
            w.openChat("2")
            val want = mapOf("1" to "DONE_UNREAD", "2" to "WORKING", "5" to "WORKING", "3" to "NEEDS_YOU", "4" to "STALLED")
            val off = want.filter { (n, s) -> w.status(n) != s }.map { (n, s) -> "#$n is ${w.status(n)} (wanted $s)" }
            log(if (off.isEmpty()) "Hero states all as planned" else "Hero states off plan: ${off.joinToString("; ")}")
            hold(10.seconds, still = "S1 hero")
        }),
        8 to ("Parallel runs, no port clashes" to {
            val three = listOf(1, 2, 5)
            w.waitUntil("#1, #2 and #5 to finish", 20.minutes, every = 5.seconds) { three.all(::finished) }
            // One path each, named: left to choose, agents test several paths (#1's output then overflows its card, so
            // its port scrolls out of view) or a 404 on purpose (a red ✗ and "Exit code 1" on camera).
            val paths = mapOf(1 to "/items/expiring", 2 to "/recipes/cookable", 5 to "/recipes/3/shopping-list")
            for (n in three) {
                w.openChat("$n")
                hold(1.seconds)
                w.send("$n", "Run `scripts/smoke.sh ${paths.getValue(n)}` once more, with just that path.")
            }
            w.waitUntil("the three smoke tests", 10.minutes, every = 3.seconds) { three.all(::finished) }
            // A narrow task list gives the three chats room: at full width their headers stack up and squeeze the
            // smoke tests off the bottom.
            val wranglerWidth = w.wranglerWidth()
            w.setWranglerWidth(0.22)
            w.sideBySide(*three.map { Wrangler.Chat("$it") }.toTypedArray())
            hold(2.seconds)
            // Each chat shows its latest smoke test at the top, expanded: `▸ Pantry on http://localhost:808x`.
            for (n in three) {
                if (!w.scrollChatTo("$n", "Run, scripts/smoke.sh", expand = true)) log("⚠ #$n: no smoke-test card to show")
            }
            hold(8.seconds, still = "S8 side by side")
            w.setWranglerWidth(wranglerWidth.toDouble())
        }),
        9 to ("Approve, then review the work" to {
            w.sideBySide(Wrangler.Chat("3"))
            hold(3.seconds)
            // Accept edits first: a mode applies to new requests, and #3 asks for its next edit the moment this one is
            // approved. Switched afterwards, that next request stayed waiting in Manual.
            w.setMode("3", "Accept edits")
            hold(2.seconds)
            w.pressInChat("3", "Yes")
            log("#3 approved")
            // Any request that was already queued before the switch still needs a Yes.
            w.pause(3.seconds)
            repeat(10) {
                if (w.status("3") != "NEEDS_YOU") return@repeat
                runCatching { w.pressInChat("3", "Yes") }.onSuccess { log("#3: approved a request queued before the switch") }
                w.pause(3.seconds)
            }
            if (w.status("3") == "NEEDS_YOU") log("#3 still needs attention: check its chat")
            w.hideToolWindow("Version Control") // a Git log left open would squeeze the diff
            val panelWidth = w.wranglerWidth()
            w.setWranglerWidth(0.22) // room for the diff's two sides
            w.taskAction("1", "Wrangler.ShowBranchChanges")
            hold(6.seconds, still = "S4a changes")
            w.setWranglerWidth(panelWidth.toDouble())
            w.taskAction("1", "Wrangler.ShowBranchHistory")
            hold(5.seconds, still = "S4b branch history")
        }),
        10 to ("Your scripts" to {
            startTask(6, "Cook a recipe", "Accept edits", prompt = null)
            w.hideToolWindow("Version Control") // S4b's Git log would take the bottom third
            val panelWidth = w.wranglerWidth()
            w.setWranglerWidth(0.22) // room for the two scripts and the chat
            w.sideBySide(
                Wrangler.File(demo.resolve(".wrangler.json")),
                Wrangler.File(demo.resolve("scripts/wrangler/setup.sh")),
                Wrangler.Chat("6"),
            )
            holdClear(6.seconds, still = "S7 your scripts") // earlier tasks' "Finished" notifications would cover setup.sh
            w.setWranglerWidth(panelWidth.toDouble())
        }),
        11 to ("Merge and clean up" to {
            w.waitUntil("#1 to finish", 10.minutes) { finished(1) }
            val branch = w.branch("1")
            // Clean Up Merged skips a branch nobody committed on: it's a task that never started, not finished work.
            check(git("rev-list", "--count", "main..$branch").trim() != "0") {
                "#1's branch has no commits of its own, so Clean Up Merged won't offer it. If main already has #1's " +
                    "fix (a previous take's merge), reset the demo repository: git reset --hard origin/main"
            }
            log("Merging $branch into main (off camera)")
            git("merge", "--no-edit", branch)
            // Before #16 was fixed, Clean Up Merged skipped tasks whose agent was alive, Idle included.
            if (w.agentRunning("1")) {
                w.taskAction("1", "Wrangler.StopAgent")
                w.waitUntil("#1's agent to stop", 1.minutes, every = 1.seconds) { !w.agentRunning("1") }
            }
            w.toolbarAction("Wrangler.CleanupMerged")
            w.waitUntil("the clean-up dialog", 1.minutes, every = 1.seconds) {
                if (w.robot.exists(NOTHING_TO_CLEAN)) {
                    w.robot.component("//div[@class='JButton' and @visible_text='OK']").press()
                    error("Clean Up Merged found nothing to clean up (see its rules in the message); dismissed it")
                }
                w.robot.exists(DELETE_BRANCHES)
            }
            w.robot.component(DELETE_BRANCHES).runJs("if (!component.isSelected()) component.doClick()", runInEdt = true)
            holdClear(4.seconds, still = "S9 clean up") // e.g. "#4 Finished: … reported a failure" in the corner
            w.robot.component("//div[@class='JButton' and @visible_text='Remove']").press()
            w.allowScriptIfAsked(10.seconds)
            w.waitUntil("#1 to be removed", 2.minutes) { w.status("1") == null }
        }),
        13 to ("Close" to {
            w.sideBySide(Wrangler.Chat("2"))
            hold(8.seconds)
        }),
    )

    private fun git(vararg args: String): String {
        val p = ProcessBuilder("git", *args).directory(demo.toFile()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "git ${args.joinToString(" ")} failed:\n$out" }
        return out
    }

    fun run(from: Int = 1, to: Int = scenes.keys.max()) {
        for ((n, scene) in scenes) {
            if (n < from || n > to) continue
            log("── Scene $n: ${scene.first}")
            scene.second()
        }
        log("── Done. Statuses: ${w.statuses()}")
    }

    companion object {
        const val NOTHING_TO_CLEAN = "//div[contains(@visible_text,'No task is ready to clean up')]"
        const val DELETE_BRANCHES = "//div[starts-with(@visible_text,'Also delete their branches')]"
    }
}
