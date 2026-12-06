package io.github.mlehmoine.wrangler.tasks

import io.github.mlehmoine.wrangler.git.StatusEntry
import io.github.mlehmoine.wrangler.WranglerBundle
import io.github.mlehmoine.wrangler.git.WorktreeOps
import java.nio.file.Files
import java.nio.file.Path

/**
 * Safe removal (DESIGN §3.6). Never `branch -D`, never delete a directory itself, and `--force` only when the
 * user explicitly chose to discard the changes they were shown, or for a clean worktree git refuses only because it
 * has submodules.
 * Order: uncommitted-work check → teardown → `git worktree remove` → optional `git branch -d`.
 * A failure at any step stops the rest.
 */
class TaskRemover(
    private val repo: Path,
    private val ops: WorktreeOps = WorktreeOps(),
) {
    sealed interface Check {
        /** Remove is blocked; the dialog lists [files] and offers Commit WIP / Open in IDE / Cancel. */
        data class Dirty(val files: List<StatusEntry>) : Check
        /** Worktree is clean. [canDeleteBranch] only when fully merged into base. */
        data class Clean(val canDeleteBranch: Boolean, val branchReason: String?) : Check
        /** Main-checkout task: removing only ends the record (DESIGN §3.8). */
        data object RecordOnly : Check
        /** Worktree directory is already gone; only the record (and stale git metadata) remain. */
        data object Missing : Check
    }

    sealed interface Result {
        data object Removed : Result
        /** [reason] completes “The project's teardown script …”, e.g. “failed (exit 2)”. */
        data class TeardownFailed(val reason: String) : Result
        data class GitRefused(val message: String, val files: List<StatusEntry>) : Result
        /** Wrangler stopped before asking git: [files] changed since the user looked (or appeared during teardown). */
        data class Changed(val message: String, val files: List<StatusEntry>) : Result
        /** Worktree removed, but `git branch -d` refused (message from git). */
        data class BranchKept(val message: String) : Result
    }

    suspend fun check(task: TaskRecord): Check {
        if (task.mainCheckout) return Check.RecordOnly
        val wt = Path.of(task.worktreePath)
        if (!Files.isDirectory(wt)) return Check.Missing
        val status = ops.status(wt, allSubmodules = true)
        if (status.hasUncommittedWork) return Check.Dirty(status.entries)
        return branchCheck(task)
    }

    /** Whether the branch may be deleted with the worktree: only when it's fully merged into its base. */
    suspend fun branchCheck(task: TaskRecord): Check.Clean {
        if (task.branch.isBlank()) return Check.Clean(false, WranglerBundle.message("taskRemover.branch.detached"))
        if (task.baseBranch.isBlank()) return Check.Clean(false, WranglerBundle.message("taskRemover.branch.noBase"))
        val merged = ops.isMerged(repo, task.branch, task.baseBranch)
        return Check.Clean(merged, if (merged) null else WranglerBundle.message("taskRemover.branch.notMerged", task.baseBranch))
    }

    suspend fun commitWip(task: TaskRecord) {
        ops.commitWip(Path.of(task.worktreePath), "WIP (wrangler): ${task.name}")
    }

    /**
     * Runs the removal. The caller must have obtained [Check.Clean] (or [Check.Missing]) first;
     * this re-checks so a race with the agent or the user can't lose work.
     *
     * @param teardown runs the project teardown; returns null on success, else why it didn't succeed (see [Result.TeardownFailed]).
     * @param discard the uncommitted files the user saw and agreed to throw away (paths from [Check.Dirty]).
     *   When set, the worktree is force-removed, but only if nothing outside that list has changed since;
     *   otherwise it's refused so the user can look at the new files first.
     */
    suspend fun remove(
        task: TaskRecord,
        deleteBranch: Boolean,
        discard: Set<String>? = null,
        teardown: (suspend () -> String?)?,
    ): Result {
        if (task.mainCheckout) return Result.Removed
        val wt = Path.of(task.worktreePath)
        if (Files.isDirectory(wt)) {
            val status = ops.status(wt, allSubmodules = true)
            if (discard == null && status.hasUncommittedWork) return Result.Changed(WranglerBundle.message("taskRemover.changed.uncommitted"), status.entries)
            if (discard != null) {
                val unseen = status.entries.filter { it.path !in discard }
                if (unseen.isNotEmpty()) return Result.Changed(WranglerBundle.message("taskRemover.changed.afterConfirm"), unseen)
            }
            // --force (discarding, or for submodules below) deletes the submodules' repositories too: never while one
            // holds history that exists nowhere else. The user agreed to lose files, not commits or stashes.
            val local = ops.submodulesWithLocalWork(wt)
            if (local == null) return Result.Changed(WranglerBundle.message("taskRemover.changed.submoduleCheckFailed"), emptyList())
            if (local.isNotEmpty())
                return Result.Changed(WranglerBundle.message("taskRemover.changed.submoduleLocalWork", local.joinToString()), emptyList())
            if (teardown != null) {
                val failure = teardown()
                if (failure != null) return Result.TeardownFailed(failure)
                // Teardown takes time, and something else may have written to the worktree meanwhile.
                if (discard != null) {
                    val unseen = ops.status(wt, allSubmodules = true).entries.filter { it.path !in discard }
                    if (unseen.isNotEmpty()) return Result.Changed(WranglerBundle.message("taskRemover.changed.duringTeardown"), unseen)
                }
            }
            var removed = if (discard != null) ops.forceRemoveWorktree(repo, wt) else ops.removeWorktree(repo, wt)
            // git refuses any worktree with submodules, clean or not; their work was checked above.
            if (!removed.ok && discard == null && "submodule" in removed.stderr && !ops.status(wt, allSubmodules = true).hasUncommittedWork)
                removed = ops.forceRemoveWorktree(repo, wt)
            if (!removed.ok) {
                val files = runCatching { ops.status(wt, allSubmodules = true).entries }.getOrDefault(emptyList())
                return Result.GitRefused(removed.stderr.trim().ifEmpty { removed.stdout.trim() }, files)
            }
        } else {
            ops.forgetMissingWorktree(repo, wt)
        }
        cleanupEmptyRoot(wt.parent)
        if (deleteBranch && task.branch.isNotBlank()) {
            val r = ops.deleteMergedBranch(repo, task.branch)
            if (!r.ok) return Result.BranchKept(r.stderr.trim())
        }
        return Result.Removed
    }

    /**
     * Removes `{repoName}.wrangler/` (or `{repoName}.fart/`, from before the rename) once it's empty
     * (DESIGN §3.2 rule 6). Only ever deletes an empty directory.
     */
    private fun cleanupEmptyRoot(root: Path?) {
        if (root == null || listOf(".wrangler", ".fart").none { root.fileName.toString().endsWith(it) }) return
        runCatching {
            Files.list(root).use { if (it.findAny().isPresent) return }
            Files.delete(root)
        }
    }
}
