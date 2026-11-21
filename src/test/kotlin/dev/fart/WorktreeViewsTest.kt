package dev.fart

import com.intellij.openapi.vcs.changes.Change
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.fart.git.FileChange
import dev.fart.tasks.TaskRecord
import dev.fart.git.WorktreeChanges
import dev.fart.ui.WorktreeViews
import java.nio.file.Files
import java.nio.file.Path

/** The worktree's files become IntelliJ Changes the standard diff viewer can show. */
class WorktreeViewsTest : BasePlatformTestCase() {
    fun testBuildsChangesForEachKindOfFile() {
        val wt = Files.createTempDirectory("fart-views")
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, wt.toString(), wt.toRealPath().toString())
        try {
            Files.writeString(wt.resolve("edited.txt"), "now\n")
            Files.writeString(wt.resolve("new.txt"), "new\n")
            Files.writeString(wt.resolve("renamed.txt"), "moved\n")
            val changes = WorktreeViews.toChanges(WorktreeChanges(wt, "0123456789abcdef", listOf(
                FileChange(FileChange.Kind.MODIFIED, "edited.txt"),
                FileChange(FileChange.Kind.UNTRACKED, "new.txt"),
                FileChange(FileChange.Kind.DELETED, "gone.txt"),
                FileChange(FileChange.Kind.RENAMED, "renamed.txt", "original.txt"),
            )))
            assertEquals(listOf(Change.Type.MODIFICATION, Change.Type.NEW, Change.Type.DELETED, Change.Type.MOVED), changes.map { it.type })
            assertEquals("original.txt", changes[3].beforeRevision!!.file.name)
            assertEquals("01234567", changes[0].beforeRevision!!.revisionNumber.asString())
            assertEquals(wt.resolve("edited.txt").toRealPath(), Path.of(changes[0].afterRevision!!.file.path).toRealPath())
            assertTrue(com.intellij.openapi.vcs.changes.actions.diff.ShowDiffAction.canShowDiff(project, changes))
        } finally {
            wt.toFile().deleteRecursively()
        }
    }

    fun testChangesTabListsTheWorktreeChanges() {
        val repo = Files.createTempDirectory("fart-tab").toRealPath()
        fun git(vararg args: String) = kotlinx.coroutines.runBlocking { dev.fart.git.GitCli().run(repo, *args).orThrow() }
        // Light tests only allow file access under their own roots.
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, repo.toString())
        try {
            git("init", "-q", "-b", "main"); git("config", "user.name", "T"); git("config", "user.email", "t@example.com")
            git("config", "commit.gpgsign", "false")
            Files.writeString(repo.resolve("a.txt"), "a\n"); git("add", "."); git("commit", "-qm", "init")
            Files.writeString(repo.resolve("a.txt"), "a\nchanged\n")
            Files.createDirectories(repo.resolve("src")); Files.writeString(repo.resolve("src/b.txt"), "new\n")

            val task = TaskRecord().apply { id = "t_tab_${System.nanoTime()}"; name = "Tab"; worktreePath = repo.toString(); branch = "main" }
            dev.fart.tasks.TaskService.getInstance(project).importLegacy(dev.fart.tasks.FartState().also { it.tasks += task })
            val file = dev.fart.ui.WorktreeChangesFile(task.id, dev.fart.git.CompareWith.Head, "Uncommitted: Tab")
            assertTrue(dev.fart.ui.WorktreeChangesEditorProvider().accept(project, file))
            val editor = dev.fart.ui.WorktreeChangesEditorProvider().createEditor(project, file) as dev.fart.ui.WorktreeChangesEditor
            com.intellij.openapi.util.Disposer.register(testRootDisposable, editor)
            // The load finishes on the EDT, which this test runs on: pump events until it's done.
            val deadline = System.currentTimeMillis() + 10_000
            while (editor.loading?.isCompleted != true && System.currentTimeMillis() < deadline) {
                com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(20)
            }
            assertTrue(editor.statusText, editor.statusText.startsWith("2 files changed uncommitted"))
            assertEquals(listOf("a.txt", "b.txt"), editor.shownChanges.map { it.virtualFile?.name ?: (it.afterRevision ?: it.beforeRevision)!!.file.name }.sorted())
            assertTrue(editor.statusText, editor.statusText.startsWith("2 files changed uncommitted"))
        } finally {
            repo.toFile().deleteRecursively()
        }
    }
}
