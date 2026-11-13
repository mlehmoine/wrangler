package dev.fart

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.fart.setup.FartConfig
import dev.fart.tasks.TaskRecord
import dev.fart.ui.NewTaskContext
import dev.fart.ui.NewTaskDialog
import java.nio.file.Files

/** Builds the real dialog headlessly so UI DSL misuse fails in tests, not in the IDE. */
class NewTaskDialogTest : BasePlatformTestCase() {
    private fun dialog(mainHolder: TaskRecord? = null, hasCommits: Boolean = true): NewTaskDialog {
        val tmp = Files.createTempDirectory("fart-dialog")
        val ctx = NewTaskContext(
            repo = tmp.resolve("myrepo"), config = FartConfig.EMPTY, template = "{user}/{slug}",
            userName = "Jane Doe", defaultBase = "main", currentBranch = "main",
            localBranches = listOf("main", "jane-doe/taken"), remoteBranches = listOf("origin/main"),
            mainDirty = false, hasCommits = hasCommits, mainHolder = mainHolder,
            worktreeRoot = tmp.resolve("myrepo.fart"), usedFallbackRoot = false,
            takenPaths = emptySet(), folders = emptyList(),
        )
        return NewTaskDialog(project, ctx, null).also { Disposer.register(testRootDisposable, it.disposable) }
    }

    fun testDerivesFieldsLive() {
        val d = dialog()
        d.taskField.text = "https://linear.app/acme/issue/ENG-123/fix-login-redirect"
        assertEquals("jane-doe/eng-123-fix-login-redirect", d.branchField.text)
        assertTrue(d.worktreeField.text.endsWith("myrepo.fart/eng-123-fix-login-redirect"))
        assertNull(d.doValidate())
    }

    fun testExistingBranchNeedsExplicitChoice() {
        val d = dialog()
        d.taskField.text = "Taken"
        assertEquals("jane-doe/taken", d.branchField.text)
        assertNotNull(d.doValidate())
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
}
