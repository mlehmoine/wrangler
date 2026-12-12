package demo

import com.intellij.remoterobot.RemoteRobot
import java.net.Socket
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val USAGE = """
usage (from the plugin repo): ./gradlew -p demo-robot -q run --args="<command>"

  setup             open the demo project, show Wrangler, full screen, Stalled after = 1 minute
  check             is everything ready for a take?
  take [from] [to]  run the take (all scenes, or scenes from..to); waits for Enter first
  scene <n>         run one scene
  scenes            list the scenes
  status            each task's status
  transcript <task> a task's chat transcript (task: issue number or name)
  files <path>...   show the demo repository's files side by side (tests the layout)
  reset             after a take: remove every task, then reset main to origin/main (asks first)
  remove <task>...  remove tasks, answering the dialogs (discards uncommitted work, deletes branches)
  probe             test every chat operation on a throwaway task (costs one tiny agent turn)
  tidy              expire notifications older than 8 s
  agent <task>...   whether each task's agent process is alive
  subagents <task>  how many tool calls each of the task's sub-agents has made
  action <task> <id>  run a Wrangler action on a task, e.g. Wrangler.ShowBranchChanges
  mode <task>       the chat's permission mode
  chat <task>       open a task's chat (the transcript reader sees only the chat on screen)
  scrollto <task> [label]  expand a chat's newest card naming label (default: the smoke test) and scroll it to the top
  width [fraction]  the Wrangler tool window's width, or set it (0.22 = 22% of the window; 600 = pixels)
  js <file.js>      run a script's body (with the driver's helpers) in the IDE and print what it returns
  texts             every visible text in the IDE
  shot <file.png>   the sandbox IDE's window as drawn, at half size

The demo repository defaults to ~/projects/wrangler-demo; set DEMO_REPO to change it.
"""

fun main(args: Array<String>) {
    val robot = RemoteRobot(System.getenv("ROBOT_URL") ?: "http://127.0.0.1:8580")
    val demo = Path.of(System.getenv("DEMO_REPO") ?: (System.getProperty("user.home") + "/projects/wrangler-demo"))
    val w = Wrangler(robot)
    val take = Take(w, demo)
    val command = args.firstOrNull()

    if (command != null && command != "help" && !reachable()) {
        System.err.println("The sandbox IDE isn't running: start it with ./gradlew runIdeForUiTests")
        exitProcess(1)
    }
    try {
        when (command) {
            "setup" -> {
                w.openProject(demo)
                w.waitUntil("the project to open", 2.seconds * 60) { w.projectOpen() }
                Thread.sleep(3000)
                w.showToolWindow("Wrangler")
                w.stallMinutes = 1
                w.fullScreen()
                println("Done. Now, once, by hand in the sandbox IDE: theme, editor font, and close tool windows you won't show.")
            }
            "check" -> exitProcess(if (check(w, demo)) 0 else 1)
            "take" -> {
                if (!check(w, demo)) exitProcess(1)
                println("\nStart recording, then press Enter here.")
                readlnOrNull()
                startClock()
                take.run(args.getOrNull(1)?.toInt() ?: 1, args.getOrNull(2)?.toInt() ?: take.scenes.keys.max())
            }
            "scene" -> {
                startClock()
                take.run(args[1].toInt(), args[1].toInt())
            }
            "scenes" -> take.scenes.forEach { (n, s) -> println("$n. ${s.first}") }
            "status" -> w.statuses().forEach { (task, status) ->
                val asking = if (status == "NEEDS_YOU") w.text("return pendingPermission(${jsString(task)})") else ""
                println("$status\t$task" + if (asking.isNotBlank()) "\t($asking)" else "")
            }
            "transcript" -> w.transcript(args[1]).forEach(::println)
            "files" -> w.sideBySide(*args.drop(1).map { Wrangler.File(demo.resolve(it)) }.toTypedArray())
            "remove" -> args.drop(1).forEach(w::removeTask)
            "action" -> w.taskAction(args[1], args[2])
            "reset" -> {
                val tasks = w.statuses().keys
                val remote = remoteBranches(demo) ?: error("couldn't list origin's branches: offline, or not signed in?")
                println("This removes every Wrangler task (${tasks.joinToString().ifEmpty { "none" }}), discarding their")
                println("uncommitted work, and resets $demo's main to origin/main. It deletes every branch but main:")
                println("  local: ${localBranches(demo).joinToString().ifEmpty { "none" }} (and those of the tasks above)")
                println("  on origin (GitHub): ${remote.joinToString().ifEmpty { "none" }}")
                print("Type yes to go on: ")
                System.out.flush()
                val answer = readlnOrNull()
                if (answer?.trim() != "yes") {
                    System.err.println(if (answer == null) "\n✗ No answer: stdin is closed, so reset can't ask. Run it from a terminal."
                        else "✗ Nothing reset: you typed \"${answer.trim()}\", not yes.")
                    exitProcess(1)
                }
                for (task in tasks) {
                    if (w.agentRunning(task)) {
                        w.taskAction(task, "Wrangler.StopAgent")
                        w.waitUntil("$task's agent to stop", 1.minutes, every = 1.seconds) { !w.agentRunning(task) }
                    }
                    w.removeTask(task)
                    log("removed $task")
                }
                check(git(demo, "branch", "--show-current").trim() == "main") { "$demo isn't on main: check it out first" }
                println(git(demo, "reset", "--hard", "origin/main").trim())
                // Removing a task doesn't always delete its branch, and agents sometimes push theirs.
                git(demo, "worktree", "prune")
                for (b in localBranches(demo)) println(git(demo, "branch", "-D", b).trim())
                for (b in remote) println(git(demo, "push", "origin", "--delete", b).trim())
                git(demo, "fetch", "--prune", "origin")
                println()
                if (!check(w, demo)) {
                    System.err.println("✗ Reset finished, but the checks above still fail.")
                    exitProcess(1)
                }
            }
            "probe" -> {
                // Exercises every chat operation the take uses, on a throwaway task with a tiny prompt.
                startClock()
                w.newTask("robot-probe", hold = 1.seconds)
                w.waitForSetup("robot-probe")
                w.setMode("robot-probe", "Manual")
                w.send("robot-probe", "Create a file named probe.txt containing the word hi. Do nothing else.")
                w.waitUntil("the probe to ask for approval", 3.seconds * 60) { w.status("robot-probe") == "NEEDS_YOU" }
                w.pressInChat("robot-probe", "Yes")
                w.waitUntil("the probe to finish", 3.seconds * 60) { w.status("robot-probe") in setOf("DONE_UNREAD", "IDLE") }
                w.transcript("robot-probe").forEach { log("  " + it.take(120)) }
                w.removeTask("robot-probe")
                log("✓ Probe passed")
            }
            "tidy" -> {
                println("notifications before: ${w.text("return com.intellij.notification.NotificationsManager.getNotificationsManager().getNotificationsOfType(com.intellij.notification.Notification, project).length")}")
                w.tidyNotifications()
                Thread.sleep(1000)
                println("notifications after: ${w.text("return com.intellij.notification.NotificationsManager.getNotificationsManager().getNotificationsOfType(com.intellij.notification.Notification, project).length")}")
            }
            "agent" -> args.drop(1).forEach { println("#$it agent running: ${w.agentRunning(it)}") }
            "subagents" -> println(w.subagentCalls(args[1]))
            "mode" -> println(w.text("var c = modeCombo(${jsString(args[1])}); return c == null ? 'no modes yet' : c.getSelectedItem().getName()"))
            "chat" -> w.openChat(args[1])
            "scrollto" -> println(if (w.scrollChatTo(args[1], args.getOrElse(2) { "Run, scripts/smoke.sh" }, expand = true)) "scrolled" else "card not found")
            "width" -> if (args.size > 1) w.setWranglerWidth(args[1].toDouble()) else println(w.wranglerWidth())
            "stallprobe" -> {
                // Runs the quiet script on a throwaway task and shows whether Wrangler counts its heartbeats as progress.
                startClock()
                w.newTask("stall-probe", hold = 1.seconds)
                w.waitForSetup("stall-probe")
                w.setMode("stall-probe", "Accept edits")
                w.send("stall-probe", "Run `scripts/integration-tests.sh` in the foreground and wait for it. Do nothing else.")
                var seenWorking = false
                while (true) {
                    val st = w.status("stall-probe")
                    val age = w.text("var c = cls('agents.SessionManager').getField('Companion').get(null).getInstance(project).existingChat(need('stall-probe').getId()); return c == null ? '-' : Math.round((java.lang.System.currentTimeMillis() - c.getLastEventAt()) / 1000)")
                    log("status=$st, seconds since progress=$age")
                    if (st == "WORKING" || st == "STALLED") seenWorking = true
                    if (seenWorking && st != "WORKING" && st != "STALLED") break
                    Thread.sleep(2000)
                }
                w.removeTask("stall-probe")
            }
            "js" -> println(w.text(java.nio.file.Files.readString(Path.of(args[1]))))
            "texts" -> robot.visibleTexts().forEach(::println)
            "shot" -> w.windowShot(Path.of(args.getOrElse(1) { "robot.png" }))
            else -> {
                System.err.println(USAGE.trimIndent())
                exitProcess(2)
            }
        }
    } catch (e: Exception) {
        System.err.println("✗ ${e.message ?: e}")
        exitProcess(1)
    }
}

private fun reachable() = runCatching { Socket("127.0.0.1", 8580).close() }.isSuccess

/** Prints what isn't ready for a take. True if everything is. */
private fun check(w: Wrangler, demo: Path): Boolean {
    val problems = mutableListOf<String>()
    if (!demo.resolve(".wrangler.json").exists()) problems += "$demo isn't the demo repository (set DEMO_REPO)"
    if (!w.projectOpen()) problems += "no project open in the sandbox IDE: run setup"
    else {
        val tasks = w.statuses()
        if (tasks.isNotEmpty()) problems += "Wrangler already has tasks: remove them first (${tasks.keys.joinToString()})"
        val unmanaged = w.unmanagedWorktrees()
        if (unmanaged.isNotEmpty()) problems += "leftover worktrees from an earlier run: ${unmanaged.joinToString()}"
        if (w.stallMinutes != 1) problems += "Stalled after is ${w.stallMinutes} min, not 1: run setup"
    }
    val dirty = git(demo, "status", "--porcelain")
    if (dirty.isNotBlank()) problems += "the demo repository's main checkout has changes:\n$dirty"
    val ahead = git(demo, "rev-list", "--count", "origin/main..main").trim()
    if (ahead != "0") problems += "the demo repository's main has $ahead commit(s) not on origin/main (a previous take's " +
        "merge?): agents would find their issues already fixed. Run git reset --hard origin/main there"
    val local = localBranches(demo)
    if (local.isNotEmpty()) problems += "leftover local branches (run reset): ${local.joinToString()}"
    val remote = remoteBranches(demo)
    if (remote == null) problems += "couldn't list origin's branches (offline, or gh/git not signed in?)"
    else if (remote.isNotEmpty()) problems += "leftover branches on origin (run reset): ${remote.joinToString()}. " +
        "New Task warns that the branch already exists"
    val busy = (8081..8090).filter { port -> runCatching { Socket("127.0.0.1", port).close() }.isSuccess }
    if (busy.isNotEmpty()) problems += "ports in use (a task's server is still running?): $busy"

    if (problems.isEmpty()) println("✓ Ready for a take.")
    else problems.forEach { println("✗ $it") }
    return problems.isEmpty()
}

/** The demo repository's local branches other than main. */
private fun localBranches(demo: Path): List<String> =
    git(demo, "for-each-ref", "--format=%(refname:short)", "refs/heads").lines().map { it.trim() }.filter { it.isNotEmpty() && it != "main" }

/** origin's branches other than main, as GitHub has them now; null if it can't be reached. */
private fun remoteBranches(demo: Path): List<String>? {
    val p = ProcessBuilder("git", "ls-remote", "--heads", "origin").directory(demo.toFile()).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    if (p.waitFor() != 0) return null
    return out.lines().mapNotNull { it.substringAfter("refs/heads/", "").ifEmpty { null } }.filter { it != "main" }
}

/** git's output; throws with that output if git fails. */
private fun git(dir: Path, vararg args: String): String {
    val p = ProcessBuilder("git", *args).directory(dir.toFile()).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    val code = p.waitFor()
    check(code == 0) { "git ${args.joinToString(" ")} failed (exit $code) in $dir:\n${out.trim().prependIndent("  ")}" }
    return out
}
