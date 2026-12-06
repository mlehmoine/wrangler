package io.github.mlehmoine.wrangler.git

import io.github.mlehmoine.wrangler.WranglerBundle
import java.nio.file.Path

data class AheadBehind(val ahead: Int, val behind: Int)

sealed interface BranchCheck {
    data object Ok : BranchCheck
    data class Invalid(val reason: String) : BranchCheck
    data class ExistsLocally(val branch: String) : BranchCheck
    data class ExistsOnRemote(val remoteRef: String) : BranchCheck
    /** git can't create `a/b` if `a` exists, or `a` if `a/b` exists. */
    data class PrefixCollision(val existing: String) : BranchCheck

    companion object {
        /** In-memory check against pre-loaded branch lists (used live by the New Task dialog). */
        fun of(branch: String, locals: Collection<String>, remotes: Collection<String>): BranchCheck {
            if (!GitRefNames.isValidBranch(branch)) return Invalid(WranglerBundle.message("worktreeOps.invalidBranch", branch))
            if (branch in locals) return ExistsLocally(branch)
            locals.firstOrNull { branch.startsWith("$it/") || it.startsWith("$branch/") }?.let { return PrefixCollision(it) }
            remotes.firstOrNull { it.substringAfter('/') == branch }?.let { return ExistsOnRemote(it) }
            return Ok
        }

        /** First free `branch-2`, `branch-3`, … */
        fun suffixed(branch: String, locals: Collection<String>, remotes: Collection<String>): String =
            generateSequence(2) { it + 1 }.map { "$branch-$it" }.first { of(it, locals, remotes) == Ok }
    }
}

/** Git operations on a repository and its worktrees. All non-destructive (DESIGN §3.6). */
class WorktreeOps(private val git: GitCli = GitCli()) {

    suspend fun userName(repo: Path): String? =
        git.run(repo, "config", "user.name").takeIf { it.ok }?.stdout?.trim()?.ifEmpty { null }

    suspend fun currentBranch(repo: Path): String? =
        git.run(repo, "symbolic-ref", "--quiet", "--short", "HEAD").takeIf { it.ok }?.stdout?.trim()?.ifEmpty { null }

    /**
     * The repository's default branch (`main` or `master`, typically): what `origin/HEAD` points at,
     * else a local `main`/`master`. See [DefaultBranch.pick].
     */
    suspend fun defaultBranch(repo: Path): String? {
        val originHead = git.run(repo, "symbolic-ref", "--quiet", "--short", "refs/remotes/origin/HEAD")
            .takeIf { it.ok }?.stdout?.trim()?.ifEmpty { null }
        return DefaultBranch.pick(originHead, localBranches(repo), remoteBranches(repo))
    }

    /** False for a freshly `git init`-ed repo: HEAD names a branch that has no commit yet. */
    suspend fun hasCommits(repo: Path): Boolean = git.run(repo, "rev-parse", "--verify", "--quiet", "HEAD").ok

    /** True if [ref] (branch, remote branch, tag, sha) names a commit. */
    suspend fun resolvesToCommit(repo: Path, ref: String): Boolean =
        isSafeRef(ref) && git.run(repo, "rev-parse", "--verify", "--quiet", "$ref^{commit}").ok

    suspend fun listWorktrees(repo: Path): List<WorktreeInfo> =
        WorktreeListParser.parse(git.run(repo, "worktree", "list", "--porcelain").orThrow().stdout)

    suspend fun localBranches(repo: Path): List<String> =
        git.run(repo, "for-each-ref", "--format=%(refname:short)", "refs/heads/").orThrow().stdout.lines().filter { it.isNotBlank() }

    suspend fun remoteBranches(repo: Path): List<String> =
        git.run(repo, "for-each-ref", "--format=%(refname:short)", "refs/remotes/").orThrow().stdout.lines()
            .filter { it.isNotBlank() && !it.endsWith("/HEAD") }

    /** Fetches the remote a base like `origin/main` lives on. Failure is non-fatal (DESIGN §3.1 step 1). */
    suspend fun fetchBaseIfRemote(repo: Path, base: String): Boolean {
        val remotes = git.run(repo, "remote").stdout.lines().filter { it.isNotBlank() }
        val remote = remotes.firstOrNull { base.startsWith("$it/") } ?: return true
        val branch = base.removePrefix("$remote/")
        if (!isSafeRef(branch)) return false
        return git.run(repo, "fetch", remote, branch).ok
    }

    /** `git switch -c <branch>` in [repo]: a new branch from the current HEAD, keeping local changes. */
    suspend fun switchToNewBranch(repo: Path, branch: String) {
        requireRef(branch)
        git.run(repo, "switch", "-c", branch).orThrow()
    }

    /**
     * `git worktree add -b <branch> <path> <base>` or, for an existing branch, `git worktree add <path> <branch>`.
     * [base] may be a remote branch (`origin/feat`): with [track], the new branch tracks it.
     */
    suspend fun addWorktree(repo: Path, path: Path, branch: String, base: String?, createBranch: Boolean, track: Boolean = false) {
        requireRef(branch); base?.let(::requireRef)
        val args = if (createBranch) listOf("worktree", "add") + listOfNotNull("--track".takeIf { track }) + listOf("-b", branch, path.toString()) + listOfNotNull(base)
        else listOf("worktree", "add", path.toString(), branch)
        git.run(repo, *args.toTypedArray()).orThrow()
    }

    suspend fun hasLocalBranch(repo: Path, branch: String): Boolean =
        isSafeRef(branch) && git.run(repo, "show-ref", "--verify", "--quiet", "refs/heads/$branch").ok

    /**
     * Whether [branch] ever moved since it was created: more than its creation entry in its reflog. A branch nobody
     * committed on is "merged" into its base too, but it isn't finished work. Unknown (no reflog) counts as not moved.
     */
    suspend fun branchMoved(repo: Path, branch: String): Boolean {
        if (!isSafeRef(branch)) return false
        val r = git.run(repo, "reflog", "show", "--format=%H", "refs/heads/$branch", "--")
        return r.ok && r.stdout.lines().count { it.isNotBlank() } > 1
    }

    /**
     * [allSubmodules]: submodule changes count whatever the repository's `submodule.*.ignore` / `diff.ignoreSubmodules`
     * say. Removal needs that; elsewhere the repository's choice stands (and it's slower in big repositories).
     */
    suspend fun status(worktree: Path, allSubmodules: Boolean = false): WorkingTreeStatus =
        GitStatusParser.parse(git.run(worktree, *listOfNotNull("status", "--porcelain=v1", "-z", "--untracked-files=all",
            "--ignore-submodules=none".takeIf { allSubmodules }).toTypedArray()).orThrow().stdout)

    /**
     * The submodules (recursively) of [worktree] holding history that exists nowhere else: stashes, or commits that no
     * remote branch or tag has. Removing the worktree deletes their repositories too. Their file changes aren't counted
     * here: the parent's [status] (with `allSubmodules`) shows them as uncommitted work, which the user can discard.
     * Empty when there's none; null when git failed.
     */
    suspend fun submodulesWithLocalWork(worktree: Path): List<String>? {
        val r = git.run(worktree, "submodule", "foreach", "--quiet", "--recursive",
            "if [ -n \"\$(git stash list)\$(git rev-list -n1 HEAD --branches --not --remotes --tags)\" ]; then echo \"\$displaypath\"; fi")
        return if (r.ok) r.stdout.lines().filter { it.isNotBlank() } else null
    }

    suspend fun aheadBehind(repo: Path, branch: String, base: String): AheadBehind? {
        if (!isSafeRef(branch) || !isSafeRef(base)) return null
        val r = git.run(repo, "rev-list", "--left-right", "--count", "$base...$branch")
        if (!r.ok) return null
        val (behind, ahead) = r.stdout.trim().split(Regex("\\s+")).map { it.toInt() }
        return AheadBehind(ahead, behind)
    }

    suspend fun isMerged(repo: Path, branch: String, base: String): Boolean =
        isSafeRef(branch) && isSafeRef(base) && git.run(repo, "merge-base", "--is-ancestor", branch, base).ok

    /** Commits everything, running the user's git hooks as normal. */
    suspend fun commitWip(worktree: Path, message: String) {
        git.run(worktree, "add", "-A").orThrow()
        git.run(worktree, "commit", "-m", message).orThrow()
    }

    /** Without `--force`: git refuses if the worktree is dirty, which is what we want by default. */
    suspend fun removeWorktree(repo: Path, worktree: Path): GitResult =
        git.run(repo, "worktree", "remove", worktree.toString())

    /**
     * `git worktree remove --force`: deletes the worktree with its uncommitted and untracked files.
     * Only for the explicit, confirmed "Discard Changes and Remove" (DESIGN §3.6). A single `--force`
     * still refuses a locked worktree.
     */
    suspend fun forceRemoveWorktree(repo: Path, worktree: Path): GitResult =
        git.run(repo, "worktree", "remove", "--force", worktree.toString())

    /** `git branch -d` only: refuses unmerged branches. */
    suspend fun deleteMergedBranch(repo: Path, branch: String): GitResult {
        requireRef(branch)
        return git.run(repo, "branch", "-d", branch)
    }

    /**
     * Drops git's record of the one worktree at [worktree] whose directory is gone; other worktrees, even ones that
     * are missing for now (an unmounted volume), keep theirs. `git worktree remove` does that for a missing directory.
     */
    suspend fun forgetMissingWorktree(repo: Path, worktree: Path): GitResult =
        git.run(repo, "worktree", "remove", worktree.toString())

    companion object {
        /**
         * Refs come from `.wrangler.json` (a base branch) and from the user. One starting with `-` would be read by git
         * as an option (e.g. `--upload-pack=<command>` to `git fetch`), so such names never reach git.
         */
        fun isSafeRef(ref: String) = ref.isNotEmpty() && !ref.startsWith("-")

        fun requireRef(ref: String) = require(isSafeRef(ref)) { WranglerBundle.message("worktreeOps.invalidRef", ref) }
    }
}

object DefaultBranch {
    private val CONVENTIONAL = listOf("main", "master")

    /**
     * Prefers the local branch, so new tasks start from what you have; falls back to the remote ref when
     * there is no local copy (it is fetched before the worktree is created).
     * [originHead] is `git symbolic-ref --short refs/remotes/origin/HEAD`, e.g. `origin/main`.
     */
    fun pick(originHead: String?, locals: Collection<String>, remotes: Collection<String>): String? {
        originHead?.let { head ->
            val name = head.removePrefix("origin/")
            return if (name in locals) name else head
        }
        CONVENTIONAL.firstOrNull { it in locals }?.let { return it }
        return CONVENTIONAL.map { "origin/$it" }.firstOrNull { it in remotes }
    }
}
