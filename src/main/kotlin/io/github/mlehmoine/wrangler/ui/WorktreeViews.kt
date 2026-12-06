package io.github.mlehmoine.wrangler.ui

import io.github.mlehmoine.wrangler.WranglerBundle
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.ByteBackedContentRevision
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.vcs.log.impl.VcsProjectLog
import com.intellij.vcs.log.visible.filters.VcsLogFilterObject
import com.intellij.vcsUtil.VcsUtil
import io.github.mlehmoine.wrangler.git.CompareWith
import io.github.mlehmoine.wrangler.git.FileChange
import io.github.mlehmoine.wrangler.git.WorktreeChanges
import io.github.mlehmoine.wrangler.git.blobAt
import io.github.mlehmoine.wrangler.git.changes
import io.github.mlehmoine.wrangler.tasks.TaskRecord
import java.nio.file.Files
import java.nio.file.Path

/**
 * Looking at a task's worktree from any window — typically the main checkout's — without opening the
 * worktree as a project: its changes in the diff viewer, and its branch in the Git log.
 */
object WorktreeViews {

    /**
     * Opens an editor tab with the worktree's changes against HEAD (uncommitted) or the base branch (everything):
     * the files as a tree, and the selected file's diff beside it.
     */
    fun showChanges(project: Project, task: TaskRecord, against: CompareWith) =
        WorktreeChangesEditor.open(project, task.id, task.name, against)

    /** Opens a Git log tab showing the task's branch. */
    fun showBranchHistory(project: Project, task: TaskRecord) {
        if (task.branch.isBlank()) {
            Messages.showInfoMessage(project, WranglerBundle.message("worktreeViews.detached", task.name), WranglerBundle.message("worktreeViews.branchHistory.title"))
            return
        }
        if (!VcsProjectLog.isAvailable(project)) {
            Messages.showInfoMessage(project, WranglerBundle.message("worktreeViews.noLog"), WranglerBundle.message("worktreeViews.branchHistory.title"))
            return
        }
        VcsProjectLog.getInstance(project).openLogTab(VcsLogFilterObject.collection(VcsLogFilterObject.fromBranch(task.branch)))
    }

    internal fun toChanges(changes: WorktreeChanges): List<Change> = changes.files.map { f ->
        val before = f.beforePath?.let { RevisionContent(filePath(changes.worktree, it), changes.worktree, changes.commit, it) }
        val after = if (f.existsNow) CurrentContentRevision(filePath(changes.worktree, f.path)) else null
        Change(before, after)
    }

    private fun filePath(root: Path, relative: String): FilePath {
        val file = root.resolve(relative)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)   // so the right side is a live, editable document
        return VcsUtil.getFilePath(file, Files.isDirectory(file))
    }

    /** A file at a commit, read with `git show` only when the diff viewer asks for it. */
    private class RevisionContent(
        private val path: FilePath,
        private val worktree: Path,
        private val commit: String,
        private val relative: String,
    ) : ByteBackedContentRevision {
        private val bytes by lazy { blobAt(worktree, commit, relative) }
        override fun getContentAsBytes(): ByteArray? = bytes
        override fun getContent(): String? = bytes?.let { String(it, path.charset) }
        override fun getFile(): FilePath = path
        override fun getRevisionNumber(): VcsRevisionNumber = Revision(commit)
    }

    private class Revision(private val hash: String) : VcsRevisionNumber {
        override fun asString(): String = hash.take(8)
        override fun compareTo(other: VcsRevisionNumber?): Int = 0
    }

    /** For tests and the tooltip: one line per file, e.g. `M src/a.kt`, `R old.kt -> new.kt`. */
    internal fun summary(files: List<FileChange>): List<String> = files.map {
        when (it.kind) {
            FileChange.Kind.RENAMED -> "R ${it.oldPath} -> ${it.path}"
            else -> "${it.kind.name.first()} ${it.path}"
        }
    }
}
