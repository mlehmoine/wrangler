package demo

import com.intellij.remoterobot.RemoteRobot
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Wrangler in the sandbox IDE, driven through the robot's JavaScript bridge.
 *
 * A task is named by its issue number (`"1"` matches ticket `wrangler-demo#1`) or by its exact name. The chat
 * transcript is Compose, which XPath can't see, so it's read and pressed through its accessibility tree.
 */
class Wrangler(val robot: RemoteRobot) {

    /** Runs [js] on the IDE's UI thread after [PRELUDE]. */
    fun run(js: String) = robot.runJs(PRELUDE + js, runInEdt = true)

    /** Runs [js] on the IDE's UI thread after [PRELUDE] and returns its value as text. */
    fun text(js: String): String = robot.callJs<String>(PRELUDE + "'' + (function () { $js })()", runInEdt = true)

    // ---- IDE setup ----

    /** Opens [path] in the sandbox IDE, as File → Open would. Does nothing if a project is already open. */
    fun openProject(path: Path) = robot.runJs(
        """
        importClass(com.intellij.openapi.project.ProjectManager)
        importClass(com.intellij.ide.impl.ProjectUtil)
        importClass(com.intellij.openapi.application.ApplicationManager)
        if (ProjectManager.getInstance().getOpenProjects().length == 0)
            ApplicationManager.getApplication().invokeLater(function () {
                ProjectUtil.openOrImport(java.nio.file.Path.of(${jsString(path.toAbsolutePath().toString())}), null, true)
            })
        """.trimIndent(),
    )

    fun projectOpen(): Boolean = robot.callJs<Boolean>(
        "com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects().length > 0", runInEdt = true,
    )

    fun showToolWindow(id: String) = run("later(function () { ToolWindowManager.getInstance(project).getToolWindow(${jsString(id)}).show() })")

    fun hideToolWindow(id: String) = run("later(function () { var w = ToolWindowManager.getInstance(project).getToolWindow(${jsString(id)}); if (w != null) w.hide() })")

    fun fullScreen() = run(
        """
        var frame = com.intellij.openapi.wm.WindowManager.getInstance().getIdeFrame(project)
        if (!frame.isInFullScreen()) later(function () { frame.toggleFullScreen(true) })
        """.trimIndent(),
    )

    /**
     * Saves the IDE window as it's drawn, at half size, whatever Space or display it's on (the robot's own
     * screenshot captures the screen, which may be showing something else).
     */
    fun windowShot(file: Path) = run(
        """
        var frame = com.intellij.openapi.wm.WindowManager.getInstance().getFrame(project)
        var root = frame.getRootPane(), w = root.getWidth(), h = root.getHeight()
        var img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        var g = img.createGraphics(); root.paint(g); g.dispose()
        var half = new java.awt.image.BufferedImage(w / 2, h / 2, java.awt.image.BufferedImage.TYPE_INT_RGB)
        var g2 = half.createGraphics()
        g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g2.drawImage(img, 0, 0, w / 2, h / 2, null); g2.dispose()
        javax.imageio.ImageIO.write(half, 'png', new java.io.File(${jsString(file.toAbsolutePath().toString())}))
        """.trimIndent(),
    )

    var stallMinutes: Int
        get() = text("return settings().getState().getStallMinutes()").toInt()
        set(value) = run("settings().getState().setStallMinutes($value)")

    // ---- Tasks ----

    /** Each task's name and status (TaskStatus: NEEDS_YOU, STALLED, DONE_UNREAD, WORKING, IDLE, …). */
    fun statuses(): Map<String, String> =
        text(
            """
            var m = model(), ts = m.getTasks(), out = []
            for (var i = 0; i < ts.size(); i++) { var t = ts.get(i); out.push(label(t) + '\t' + m.status(t).name()) }
            return out.join('\n')
            """.trimIndent(),
        ).lines().filter { it.isNotBlank() }.associate { it.substringBefore('\t') to it.substringAfter('\t') }

    /** The status of task [ref], or null if there's no such task. */
    fun status(ref: String): String? =
        text("var t = task(${jsString(ref)}); return t == null ? '' : model().status(t).name()").ifEmpty { null }

    /** The setup script's state for task [ref]: NONE, RUNNING, FAILED, OK or SKIPPED. */
    fun setup(ref: String): String = text("return need(${jsString(ref)}).getSetup().name()")

    /** Whether task [ref]'s agent process is alive: Idle counts, and Clean Up Merged skips such tasks. */
    fun agentRunning(ref: String): Boolean = text(
        "return cls('agents.SessionManager').getField('Companion').get(null).getInstance(project).status(need(${jsString(ref)}).getId()).getRunning()",
    ) == "true"

    fun branch(ref: String): String = text("return need(${jsString(ref)}).getBranch()")

    /** Worktrees of the repository that Wrangler doesn't track (left over from another IDE's run). */
    fun unmanagedWorktrees(): List<String> =
        text("var u = model().getUnmanaged(), out = []; for (var i = 0; i < u.size(); i++) out.push(u.get(i).getPath()); return out.join('\\n')")
            .lines().filter { it.isNotBlank() }

    /**
     * Opens New Task, types [taskText], holds for [hold] (the still of the dialog), and creates the task. If the
     * Run Project Script? dialog appears, presses Allow.
     */
    fun newTask(taskText: String, hold: Duration = 3.seconds) {
        // The button is in the Wrangler tool window, which may be hidden behind another one.
        if (!robot.exists(NEW_TASK_BUTTON)) showToolWindow("Wrangler")
        robot.component(NEW_TASK_BUTTON).press()
        robot.component(TASK_FIELD).typeText(taskText)
        Thread.sleep(hold.inWholeMilliseconds)
        robot.component(CREATE_TASK_BUTTON).press()
        allowScriptIfAsked()
    }

    /** Presses Allow on Run Project Script? if it appears within [within]. */
    fun allowScriptIfAsked(within: Duration = 6.seconds): Boolean {
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < within) {
            if (robot.exists(ALLOW_SCRIPT_BUTTON)) {
                robot.component(ALLOW_SCRIPT_BUTTON).press()
                return true
            }
            Thread.sleep(500)
        }
        return false
    }

    /** Waits until task [ref]'s setup script has finished; fails if it failed. */
    fun waitForSetup(ref: String, timeout: Duration = Duration.parse("5m")) {
        waitUntil("#$ref's setup to finish", timeout) {
            when (val s = runCatching { setup(ref) }.getOrNull()) {
                "FAILED" -> error("#$ref's setup failed: see its setup card")
                "OK", "SKIPPED" -> true
                else -> s == "NONE" && status(ref) == "IDLE"
            }
        }
    }

    /** Opens (or brings forward) task [ref]'s chat. */
    fun openChat(ref: String) = run("later(function () { chatFiles().open(need(${jsString(ref)}), true) })")

    /** Runs a Wrangler action (for example `Wrangler.ShowChanges`) on task [ref], as its context menu would. */
    fun taskAction(ref: String, actionId: String) {
        // The task list's actions need it on screen; a hidden tool window may not have built it yet.
        showToolWindow("Wrangler")
        waitUntil("the Wrangler task list to show", 10.seconds) {
            text("var tw = ToolWindowManager.getInstance(project).getToolWindow('Wrangler'); try { return tw.isVisible() && taskTree().isShowing() } catch (e) { return false }") == "true"
        }
        run(
        """
        var t = need(${jsString(ref)}), tree = taskTree(), row = -1
        for (var i = 0; i < tree.getRowCount(); i++) {
            var o = tree.getPathForRow(i).getLastPathComponent().getUserObject()
            if (o != null && typeof o.getTask === 'function' && o.getTask().getId() == t.getId()) { row = i; break }
        }
        if (row < 0) throw 'task not in the list: ' + ${jsString(ref)}
        tree.setSelectionRow(row)
        tree.scrollRowToVisible(row)
        action(${jsString(actionId)}, tree)
        """.trimIndent(),
        )
    }

    /**
     * Removes task [ref] through Remove Task, answering its dialogs: discards uncommitted work, deletes the branch,
     * and allows the teardown script. The agent must not be working.
     */
    fun removeTask(ref: String) {
        taskAction(ref, "Wrangler.RemoveTask")
        val discard = "//div[@class='JButton' and starts-with(@visible_text,'Discard Changes and Remove')]"
        val deleteBranch = "//div[starts-with(@visible_text,'Also delete branch ')]"
        val confirm = "//div[@class='JButton' and (@visible_text='Discard and Remove' or @visible_text='Remove')]"
        waitUntil("#$ref to be removed", 2.seconds * 60, every = 1.seconds) {
            when {
                robot.exists(discard) -> robot.component(discard).press()
                robot.exists(deleteBranch) -> {
                    robot.component(deleteBranch).runJs("if (!component.isSelected()) component.doClick()", runInEdt = true)
                    robot.component(confirm).press()
                }
                robot.exists(ALLOW_SCRIPT_BUTTON) -> robot.component(ALLOW_SCRIPT_BUTTON).press()
            }
            status(ref) == null
        }
    }

    /** Runs a Wrangler toolbar action (for example `Wrangler.CleanupMerged`). */
    fun toolbarAction(actionId: String) = run("action(${jsString(actionId)}, taskTree())")

    // ---- Chat ----

    /** Picks the chat's permission mode by its label: Manual, Accept edits, Plan, Auto or Bypass permissions. */
    fun setMode(ref: String, label: String) {
        waitUntil("#$ref's modes to load", 2.seconds * 60, quiet = true) {
            text("return modeCombo(${jsString(ref)}) != null") == "true"
        }
        run(
            """
            var combo = modeCombo(${jsString(ref)}), found = -1
            for (var i = 0; i < combo.getItemCount(); i++) if (combo.getItemAt(i).getName() == ${jsString(label)}) found = i
            if (found < 0) throw 'no mode ' + ${jsString(label)}
            combo.setSelectedIndex(found)
            """.trimIndent(),
        )
    }

    /** Types [prompt] into the chat's message box, a character at a time, and presses Send. */
    fun send(ref: String, prompt: String, millisPerChar: Long = 20) {
        for (ch in prompt) {
            run(
                """
                var editor = one(chatRoot(${jsString(ref)}), function (c) { return c.getClass().getSimpleName() == 'EditorComponentImpl' }).getEditor()
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, new java.lang.Runnable({ run: function () {
                    var d = editor.getDocument(); d.insertString(d.getTextLength(), ${jsString("$ch")})
                    editor.getCaretModel().moveToOffset(d.getTextLength())
                } }))
                """.trimIndent(),
            )
            Thread.sleep(millisPerChar)
        }
        Thread.sleep(400)
        // A click on a Send button that isn't enabled yet does nothing, and the draft is lost when the chat is next
        // closed: keep clicking until the message box empties.
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            run(
                """
                var send = one(chatRoot(${jsString(ref)}), function (c) { return typeof c.doClick === 'function' && c.getText() == 'Send' })
                later(function () { if (send.isEnabled()) send.doClick() })
                """.trimIndent(),
            )
            Thread.sleep(1500)
            if (messageBox(ref).isBlank()) return
            if (start.elapsedNow() > 60.seconds) error("#$ref: the message is still in its box after a minute of pressing Send")
        }
    }

    /** What's typed in the chat's message box. */
    fun messageBox(ref: String): String = text(
        "return one(chatRoot(${jsString(ref)}), function (c) { return c.getClass().getSimpleName() == 'EditorComponentImpl' }).getEditor().getDocument().getText()",
    )

    /** The chat transcript's text, one line per card or paragraph (through accessibility: it's Compose). */
    /**
     * How many tool calls each of task [ref]'s sub-agents has made so far, in the order they started: from Wrangler's
     * chat model, so cards that are off screen or collapsed count too.
     */
    fun subagentCalls(ref: String): List<Int> = text(
        """
        var chat = cls('agents.SessionManager').getField('Companion').get(null).getInstance(project).existingChat(need(${jsString(ref)}).getId())
        if (chat == null) return ''
        var items = chat.getState().getValue().getItems(), agents = [], counts = {}
        for (var i = 0; i < items.size(); i++) {
            var it = items.get(i)
            if (typeof it.getSubagent !== 'function') continue
            if (it.getSubagent()) { agents.push('' + it.getId()); counts['' + it.getId()] = 0 }
            var parent = it.getParentId()
            if (parent != null && counts['' + parent] !== undefined) counts['' + parent]++
        }
        return agents.map(function (a) { return counts[a] }).join(',')
        """.trimIndent(),
    ).split(',').mapNotNull { it.trim().toIntOrNull() }

    fun transcript(ref: String): List<String> =
        text("return accessible(${jsString(ref)}).map(function (n) { return n.name.replace(/\\n/g, ' ⏎ ') }).join('\\n')")
            .lines().filter { it.isNotBlank() }

    /**
     * Presses something in the chat transcript by its accessible name: a permission card's "Yes", or a tool call
     * card (which expands it). An exact match wins; otherwise the [last] (or first) name containing [label].
     */
    fun pressInChat(ref: String, label: String, last: Boolean = false, unlessContains: String? = null) = run(
        """
        var pressable = accessible(${jsString(ref)}).filter(function (n) { return n.ac.getAccessibleAction() != null })
        var exact = pressable.filter(function (n) { return n.name == ${jsString(label)} })
        var partial = pressable.filter(function (n) {
            return n.name.indexOf(${jsString(label)}) >= 0 && ${unlessContains?.let { "n.name.indexOf(${jsString(it)}) < 0" } ?: "true"}
        })
        var hit = exact.length > 0 ? exact[0] : (partial.length == 0 ? null : partial[${if (last) "partial.length - 1" else "0"}])
        if (hit == null) throw 'nothing to press in the chat matching ' + ${jsString(label)}
        hit.ac.getAccessibleAction().doAccessibleAction(0)
        """.trimIndent(),
    )

    /**
     * Brings the chat's newest transcript card whose name contains [label] to [top] pixels below the transcript's top,
     * or as near as it goes (a card near the end can't scroll higher than the end allows), expanding it if [expand].
     * Returns false if the card isn't on screen afterwards.
     *
     * The transcript is a lazy list: only cards on screen are in the accessibility tree, and their order there isn't
     * reliably the order on screen. So it starts from the end, scrolls up until a card turns up, and always takes the
     * lowest one on screen, which is the newest (or with [oldest], the highest: the first of a run of cards).
     */
    fun scrollChatTo(ref: String, label: String, expand: Boolean = false, top: Int = 12, oldest: Boolean = false): Boolean {
        repeat(8) { wheel(ref, 25) }
        Thread.sleep(500)
        var expanded = !expand
        var previous: Int? = null
        var stuck = 0
        repeat(80) {
            // "<card's offset from the transcript's top> <transcript height> <expanded>", or "none <height>".
            val parts = text(
                """
                var panel = one(chatRoot(${jsString(ref)}), function (c) { return c.getClass().getSimpleName() == 'ComposePanel' })
                var hit = lowestCard(${jsString(ref)}, ${jsString(label)}, $oldest)
                if (hit == null) return 'none ' + panel.getHeight()
                return Math.round(hit.ac.getAccessibleComponent().getLocationOnScreen().y - panel.getLocationOnScreen().y) +
                    ' ' + panel.getHeight() + ' ' + (hit.name.indexOf('▾') >= 0)
                """.trimIndent(),
            ).trim().split(" ")
            val offset = parts[0].toDoubleOrNull()?.toInt()
            val height = parts[1].toDoubleOrNull()?.toInt() ?: 0
            if (offset != null && !expanded) {
                if (parts.getOrNull(2) != "true") {
                    run("var hit = lowestCard(${jsString(ref)}, ${jsString(label)}, $oldest); if (hit != null) hit.ac.getAccessibleAction().doAccessibleAction(0)")
                    Thread.sleep(800)
                }
                expanded = true
                previous = null
                return@repeat
            }
            val visible = offset != null && offset in 0 until height - 30
            // Scrolling no longer moves it: it's as high (or low) as the chat goes.
            if (offset != null && offset == previous) { if (++stuck >= 2) return visible } else stuck = 0
            previous = offset
            val notches = when {
                offset == null -> -2                   // not on screen yet: it's above, as this started from the end
                offset in top - 15..top + 15 -> return true
                offset > top -> ((offset - top) / 60).coerceIn(1, 5)
                else -> -((top - offset) / 60).coerceIn(1, 5)
            }
            wheel(ref, notches)
            Thread.sleep(250)
        }
        return false
    }

    /** Expands (or collapses) every card on screen whose name contains [label]; returns how many it pressed. */
    fun setCardsExpanded(ref: String, label: String, expanded: Boolean): Int = text(
        """
        var hits = accessible(${jsString(ref)}).filter(function (n) {
            return n.name.indexOf(${jsString(label)}) >= 0 && n.ac.getAccessibleAction() != null &&
                n.name.indexOf(${jsString(if (expanded) "▸" else "▾")}) >= 0
        })
        for (var i = 0; i < hits.length; i++) hits[i].ac.getAccessibleAction().doAccessibleAction(0)
        return hits.length
        """.trimIndent(),
    ).trim().toDouble().toInt()

    /** Turns the mouse wheel over the chat's transcript, without moving the pointer: positive scrolls down. */
    private fun wheel(ref: String, notches: Int) = run(
        """
        var panel = one(chatRoot(${jsString(ref)}), function (c) { return c.getClass().getSimpleName() == 'ComposePanel' })
        var x = Math.floor(panel.getWidth() / 2), y = Math.floor(panel.getHeight() / 3)
        var target = javax.swing.SwingUtilities.getDeepestComponentAt(panel, x, y) || panel
        var p = javax.swing.SwingUtilities.convertPoint(panel, x, y, target)
        later(function () {
            target.dispatchEvent(new java.awt.event.MouseWheelEvent(target, java.awt.event.MouseEvent.MOUSE_WHEEL,
                java.lang.System.currentTimeMillis(), 0, p.x, p.y, 0, false,
                java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, $notches))
        })
        """.trimIndent(),
    )

    /** The Wrangler tool window's width in pixels. */
    fun wranglerWidth(): Int = text("return ToolWindowManager.getInstance(project).getToolWindow('Wrangler').getComponent().getWidth()").trim().toDouble().toInt()

    /** Sets the Wrangler tool window's width: a [fraction] of the IDE window's when under 1, else pixels. */
    fun setWranglerWidth(fraction: Double) = run(
        """
        var tw = ToolWindowManager.getInstance(project).getToolWindow('Wrangler')
        var frame = com.intellij.openapi.wm.WindowManager.getInstance().getFrame(project)
        var want = $fraction < 1 ? Math.round(frame.getWidth() * $fraction) : $fraction
        later(function () { tw.stretchWidth(want - tw.getComponent().getWidth()) })
        """.trimIndent(),
    )

    // ---- Editor layout ----

    sealed interface Pane
    data class Chat(val ref: String) : Pane
    data class File(val path: Path) : Pane

    /** Closes every editor tab and shows [panes] side by side in equal columns, left to right. */
    fun sideBySide(vararg panes: Pane) {
        val files = panes.joinToString(", ") {
            when (it) {
                is Chat -> "chatFiles().file(need(${jsString(it.ref)}))"
                is File -> "com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(${jsString(it.path.toAbsolutePath().toString())})"
            }
        }
        run(
            """
            var files = [$files]
            for (var i = 0; i < files.length; i++) if (files[i] == null) throw 'no such file: pane ' + i
            var mgr = com.intellij.openapi.fileEditor.ex.FileEditorManagerEx.getInstanceEx(project)
            later(function () {
                mgr.closeAllFiles()
                mgr.openFile(files[0], true)
                for (var i = 1; i < files.length; i++) {
                    var before = java.util.Arrays.asList(mgr.getWindows())
                    var current = mgr.getCurrentWindow()
                    mgr.createSplitter(javax.swing.SwingConstants.VERTICAL, current)
                    var windows = mgr.getWindows(), added = null
                    for (var w = 0; w < windows.length; w++) if (!before.contains(windows[w])) added = windows[w]
                    mgr.setCurrentWindow(added)
                    mgr.openFile(files[i], true)
                    added.closeFile(files[i - 1])
                }
                // Each split halved the column on its right: make them equal.
                var depth = 0
                ;(function walk(c) {
                    if (typeof c.setProportion === 'function' && typeof c.getFirstComponent === 'function') {
                        c.setProportion(1.0 / (files.length - depth)); depth++
                    }
                    if (typeof c.getComponents === 'function') { var k = c.getComponents(); for (var j = 0; j < k.length; j++) walk(k[j]) }
                })(mgr.getSplitters())
            })
            """.trimIndent(),
        )
    }

    // ---- Notifications ----

    /**
     * How long a notification stays before [tidyNotifications] expires it; null keeps them. IntelliJ fades a balloon
     * only after it sees real mouse or keyboard input, which a take has none of, so without this they pile up.
     */
    var notificationLifetime: Duration? = 8.seconds

    /** Expires notifications older than [notificationLifetime], as they'd fade with someone at the keyboard. */
    fun tidyNotifications() {
        val lifetime = notificationLifetime ?: return
        run(
            """
            var ns = com.intellij.notification.NotificationsManager.getNotificationsManager()
                .getNotificationsOfType(com.intellij.notification.Notification, project)
            var cutoff = java.lang.System.currentTimeMillis() - ${lifetime.inWholeMilliseconds}
            for (var i = 0; i < ns.length; i++) if (ns[i].getTimestamp() < cutoff) ns[i].expire()
            """.trimIndent(),
        )
    }

    /** Sleeps for [d], expiring notifications as they age. */
    fun pause(d: Duration) {
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < d) {
            runCatching { tidyNotifications() }
            Thread.sleep(minOf(1.seconds, d - start.elapsedNow()).coerceAtLeast(Duration.ZERO).inWholeMilliseconds)
        }
    }

    // ---- Waiting ----

    /** Polls [condition] every [every] until it's true; fails after [timeout]. Prints what it waits for. */
    fun waitUntil(what: String, timeout: Duration, every: Duration = 2.seconds, quiet: Boolean = false, condition: () -> Boolean) {
        if (!quiet) log("… waiting for $what")
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            if (runCatching(condition).getOrElse { if (it is IllegalStateException) throw it else false }) return
            if (start.elapsedNow() > timeout) error("gave up after $timeout waiting for $what (statuses: ${statuses()})")
            pause(every)
        }
    }

    companion object {
        const val NEW_TASK_BUTTON = "//div[@class='ActionButton' and contains(@accessiblename.key,'action.Wrangler.NewTask.text')]"
        const val TASK_FIELD = "//div[@class='JBTextField' and @accessiblename.key='newTaskDialog.label.task']"
        const val CREATE_TASK_BUTTON = "//div[@class='JButton' and @accessiblename.key='newTaskDialog.ok']"
        const val ALLOW_SCRIPT_BUTTON = "//div[@class='JButton' and @visible_text='Allow']"
        const val CLEANUP_BUTTON = "//div[@class='ActionButton' and contains(@accessiblename.key,'action.Wrangler.CleanupMerged')]"

        /**
         * Helpers every script starts with. Plain `var`: Rhino mishandles const and let in recursive functions.
         * Wrangler's classes come from its plugin class loader, which the robot's scripts can't import directly.
         */
        private val PRELUDE = """
            importClass(com.intellij.openapi.project.ProjectManager)
            importClass(com.intellij.openapi.application.ApplicationManager)
            importClass(com.intellij.openapi.application.ModalityState)
            importClass(com.intellij.openapi.fileEditor.FileEditorManager)
            importClass(com.intellij.openapi.wm.ToolWindowManager)
            importClass(com.intellij.openapi.actionSystem.ActionManager)
            var project = ProjectManager.getInstance().getOpenProjects()[0]
            var loader = com.intellij.ide.plugins.PluginManagerCore.getPlugin(
                com.intellij.openapi.extensions.PluginId.getId('io.github.mlehmoine.wrangler')).getPluginClassLoader()
            function cls(n) { return java.lang.Class.forName('io.github.mlehmoine.wrangler.' + n, true, loader) }
            function model() { return cls('tasks.TaskService').getField('Companion').get(null).getInstance(project).getModel().getValue() }
            function settings() { return ApplicationManager.getApplication().getService(cls('settings.WranglerSettings')) }
            function chatFiles() { return project.getService(cls('ui.chat.ChatFiles')) }
            function label(t) { return '' + t.getName() }
            function task(ref) {
                var ts = model().getTasks(), suffix = '#' + ref
                for (var i = 0; i < ts.size(); i++) {
                    var t = ts.get(i), id = '' + t.getTicketId()
                    if (!t.getArchived() && (id.slice(-suffix.length) == suffix || ('' + t.getName()) == ref)) return t
                }
                return null
            }
            function pendingPermission(ref) {
                var a = model().getAgents().get(need(ref).getId())
                return a == null || a.getActivity() == null ? '' : '' + a.getActivity()
            }
            function need(ref) { var t = task(ref); if (t == null) throw 'no task ' + ref; return t }
            function later(f) { ApplicationManager.getApplication().invokeLater(new java.lang.Runnable({ run: f }), ModalityState.any()) }
            function all(root, pred) {
                var out = []
                ;(function walk(c) {
                    if (pred(c)) out.push(c)
                    if (typeof c.getComponents === 'function') { var k = c.getComponents(); for (var i = 0; i < k.length; i++) walk(k[i]) }
                })(root)
                return out
            }
            function one(root, pred, what) { var r = all(root, pred); if (r.length == 0) throw (what || 'component') + ' not found'; return r[0] }
            function chatRoot(ref) {
                var eds = FileEditorManager.getInstance(project).getEditors(chatFiles().file(need(ref)))
                if (eds.length == 0) throw 'chat not open: ' + ref
                return eds[0].getComponent()
            }
            function modeCombo(ref) {
                var r = all(chatRoot(ref), function (c) {
                    return typeof c.getItemCount === 'function' && c.getItemCount() > 0 && ('' + c.getItemAt(0)).indexOf('SessionMode(') == 0
                })
                return r.length == 0 ? null : r[0]
            }
            function accessible(ref) {
                var panel = one(chatRoot(ref), function (c) { return c.getClass().getSimpleName() == 'ComposePanel' }), out = []
                ;(function walk(ac) {
                    if (ac == null) return
                    var name = ac.getAccessibleName()
                    if (name != null && ('' + name).length > 0) out.push({ ac: ac, name: '' + name })
                    for (var i = 0; i < ac.getAccessibleChildrenCount(); i++) { var c = ac.getAccessibleChild(i); if (c != null) walk(c.getAccessibleContext()) }
                })(panel.getAccessibleContext())
                return out
            }
            function lowestCard(ref, label, highest) {
                var panel = one(chatRoot(ref), function (c) { return c.getClass().getSimpleName() == 'ComposePanel' })
                var top = panel.getLocationOnScreen().y, bottom = top + panel.getHeight(), best = null, bestY = -1
                var hits = accessible(ref)
                for (var i = 0; i < hits.length; i++) {
                    var n = hits[i], comp = n.ac.getAccessibleComponent()
                    if (n.name.indexOf(label) < 0 || n.ac.getAccessibleAction() == null || comp == null) continue
                    var y = comp.getLocationOnScreen().y
                    if (y >= top - 400 && y < bottom && (best == null || (highest ? y < bestY : y > bestY))) { best = n; bestY = y }
                }
                return best
            }
            function taskTree() {
                return one(ToolWindowManager.getInstance(project).getToolWindow('Wrangler').getComponent(), function (c) {
                    return typeof c.getRowCount === 'function' && typeof c.getPathForRow === 'function'
                }, "Wrangler's task list")
            }
            function action(id, component) {
                later(function () { var am = ActionManager.getInstance(); am.tryToExecute(am.getAction(id), null, component, 'WranglerDemoRobot', true) })
            }
        """.trimIndent() + "\n"
    }
}

private var takeStart = TimeSource.Monotonic.markNow()

/** Starts the clock [log] prints: call it when the recording starts. */
fun startClock() { takeStart = TimeSource.Monotonic.markNow() }

/** Prints [message] with the time since [startClock], so stills can be found in the recording. */
fun log(message: String) {
    val s = takeStart.elapsedNow().inWholeSeconds
    println("[%02d:%02d] %s".format(s / 60, s % 60, message))
}
