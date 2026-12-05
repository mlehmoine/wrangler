package io.github.mlehmoine.wrangler

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.mlehmoine.wrangler.git.WorktreeInfo
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import io.github.mlehmoine.wrangler.ui.NewTaskContext
import io.github.mlehmoine.wrangler.ui.NewTaskDialog
import java.nio.file.Files

/** Builds the real dialog headlessly so UI DSL misuse fails in tests, not in the IDE. */
class NewTaskDialogTest : BasePlatformTestCase() {
    private val tmp = Files.createTempDirectory("wrangler-dialog")

    private fun dialog(mainHolder: TaskRecord? = null, hasCommits: Boolean = true, unmanaged: List<WorktreeInfo> = emptyList()): NewTaskDialog {
        val ctx = NewTaskContext(
            template = "{user}/{slug}",
            userName = "Jane Doe", defaultBase = "main", currentBranch = "main",
            localBranches = listOf("main", "jane-doe/taken"), remoteBranches = listOf("origin/main"),
            mainDirty = false, hasCommits = hasCommits, mainHolder = mainHolder,
            worktreeRoot = tmp.resolve("myrepo.wrangler"), usedFallbackRoot = false,
            takenPaths = emptySet(), folders = emptyList(), unmanaged = unmanaged,
        )
        return NewTaskDialog(project, ctx, null).also { Disposer.register(testRootDisposable, it.disposable) }
    }

    fun testDerivesFieldsLive() {
        val d = dialog()
        d.taskField.text = "https://linear.app/acme/issue/ENG-123/fix-login-redirect"
        assertEquals("jane-doe/eng-123-fix-login-redirect", d.branchField.text)
        assertTrue(d.worktreeField.text.endsWith("myrepo.wrangler/eng-123-fix-login-redirect"))
        assertNull(d.doValidate())
    }

    fun testWorktreeDirectoryMustBeAFullPath() {
        val d = dialog()
        d.taskField.text = "Fix login"
        d.worktreeField.text = "my-worktree"
        assertNotNull(d.doValidate())
        d.worktreeField.text = tmp.resolve("elsewhere/fix-login").toString()
        assertNull(d.doValidate())
    }

    fun testExistingBranchNeedsExplicitChoice() {
        val d = dialog()
        d.taskField.text = "Taken"
        assertEquals("jane-doe/taken", d.branchField.text)
        val error = d.doValidate()
        assertNotNull(error)
        assertTrue("Create must stay enabled so fixing the input can succeed", error!!.okEnabled)
        d.useExisting.isSelected = true
        assertNull(d.doValidate())
    }

    fun testRepoWithoutCommitsOffersOnlyMainCheckout() {
        val d = dialog(hasCommits = false)
        assertTrue(d.inMain.isSelected)
        d.taskField.text = "First task"
        assertNull(d.doValidate())
    }

    fun testMainCheckoutDisabledWhileHeld() {
        val holder = TaskRecord().apply { id = "t_1"; name = "ENG-131 Add CSV export"; mainCheckout = true }
        assertFalse(dialog(holder).inMain.isEnabled)
    }

    fun testExistingWorktreeDisabledWhenNoneUnmanaged() {
        assertFalse(dialog().inExisting.isEnabled)
    }

    fun testAdoptsExistingWorktree() {
        val dir = Files.createDirectories(tmp.resolve("old-feature"))
        val wt = WorktreeInfo(path = dir.toString(), head = "abc123", branch = "jane/old-feature")
        val d = dialog(unmanaged = listOf(wt))
        d.inExisting.doClick()
        assertEquals("jane/old-feature", d.branchField.text)
        assertFalse(d.branchField.isEnabled)
        assertNull(d.doValidate())   // name defaults to the branch
        val req = d.request()
        assertEquals(wt, req.existingWorktree)
        assertEquals(dir, req.worktreePath)
        assertEquals("jane/old-feature", req.naming.name)
        assertFalse(req.createBranch)
        assertEquals("old-feature", req.naming.slug)

        d.taskField.text = "ENG-9 Finish the old feature"
        assertEquals("jane/old-feature", d.branchField.text)   // typing never renames an existing branch
        assertEquals("ENG-9 Finish the old feature", d.request().naming.name)
    }

    fun testBaseBranchDefaultsAndCanBeChanged() {
        val d = dialog()
        d.taskField.text = "Something"
        assertEquals("main", d.baseField.text)
        assertEquals(listOf("main", "jane-doe/taken", "origin/main"), d.baseChoices)
        assertEquals("main", d.request().baseBranch)
        d.baseField.text = "origin/main"
        assertEquals("origin/main", d.request().baseBranch)
    }

    fun testTypingFiltersTheBranchList() {
        val field = io.github.mlehmoine.wrangler.ui.BranchPickerField(listOf("master", "jane/test-branch", "jane/pass-login", "origin/Assets"), "master")
        field.text = "ass"
        assertEquals(listOf("jane/pass-login", "origin/Assets"), field.shown)   // substring, case-insensitive
        field.text = "zzz"
        assertEquals(emptyList<String>(), field.shown)
        field.text = ""
        assertEquals(4, field.shown.size)
    }
}
