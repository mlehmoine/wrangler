package io.github.mlehmoine.wrangler.repo

import java.nio.file.Files
import java.nio.file.Path

/**
 * Where a directory sits in git terms. [mainRoot] is the repository's main checkout, shared by all of its
 * worktrees; [worktreeRoot] is the checkout containing the directory (equal to [mainRoot] in the main checkout).
 */
data class RepoLocation(val mainRoot: Path, val worktreeRoot: Path) {
    val isLinkedWorktree: Boolean get() = mainRoot != worktreeRoot
}

/**
 * Finds the repository by reading `.git` directly, with no git process, so it is cheap enough to call
 * from the EDT. A linked worktree's `.git` file points at `<common>/worktrees/<name>`, whose `commondir`
 * file points back at the shared `.git`; the main checkout is that directory's parent.
 */
object RepoLocator {
    fun locate(start: Path): RepoLocation? {
        var dir: Path? = runCatching { start.toRealPath() }.getOrElse { start.toAbsolutePath().normalize() }
        while (dir != null) {
            val dotGit = dir.resolve(".git")
            when {
                Files.isDirectory(dotGit) -> return RepoLocation(dir, dir)
                Files.isRegularFile(dotGit) -> return fromGitFile(dir, dotGit)
            }
            dir = dir.parent
        }
        return null
    }

    private fun fromGitFile(worktree: Path, dotGit: Path): RepoLocation {
        val gitDir = runCatching {
            Files.readAllLines(dotGit).firstOrNull { it.startsWith("gitdir:") }?.removePrefix("gitdir:")?.trim()
        }.getOrNull()?.let { worktree.resolve(it).normalize() } ?: return RepoLocation(worktree, worktree)
        val commonFile = gitDir.resolve("commondir")
        // No commondir: a submodule or a separate git dir, not a linked worktree. It's its own repository.
        if (!Files.isRegularFile(commonFile)) return RepoLocation(worktree, worktree)
        val common = runCatching { gitDir.resolve(Files.readString(commonFile).trim()).toRealPath() }.getOrNull()
            ?: return RepoLocation(worktree, worktree)
        // A bare common dir has no main checkout; treat each worktree as its own root, as before.
        if (common.fileName?.toString() != ".git") return RepoLocation(worktree, worktree)
        return RepoLocation(common.parent, worktree)
    }

    /** True when both paths name the same directory (symlinks resolved when they exist). */
    fun samePath(a: String, b: String): Boolean = norm(a) == norm(b)

    fun norm(p: String): String =
        runCatching { Path.of(p).toRealPath().toString() }.getOrElse { Path.of(p).toAbsolutePath().normalize().toString() }
}
