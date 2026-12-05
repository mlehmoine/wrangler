package io.github.mlehmoine.wrangler.git

import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** One changed file in a worktree, relative to its root. [oldPath] is set for renames. */
data class FileChange(val kind: Kind, val path: String, val oldPath: String? = null) {
    enum class Kind { ADDED, MODIFIED, DELETED, RENAMED, UNTRACKED }
    /** The path the file had at the compared revision, if it existed there. */
    val beforePath: String? get() = when (kind) {
        Kind.ADDED, Kind.UNTRACKED -> null
        Kind.RENAMED -> oldPath
        else -> path
    }
    val existsNow: Boolean get() = kind != Kind.DELETED
}

object NameStatusParser {
    /**
     * Parses `git diff --name-status -z -M`: `M\0path\0`, `A\0path\0`, `D\0path\0`, `T\0path\0`,
     * `R<score>\0old\0new\0`, `C<score>\0src\0new\0`.
     */
    fun parse(output: String): List<FileChange> {
        val parts = output.split('\u0000')
        val result = mutableListOf<FileChange>()
        var i = 0
        while (i < parts.size) {
            val status = parts[i]
            if (status.isEmpty()) { i++; continue }
            when (status[0]) {
                'R' -> { result += FileChange(FileChange.Kind.RENAMED, parts.getOrNull(i + 2) ?: break, parts[i + 1]); i += 3 }
                'C' -> { result += FileChange(FileChange.Kind.ADDED, parts.getOrNull(i + 2) ?: break); i += 3 }
                'A' -> { result += FileChange(FileChange.Kind.ADDED, parts.getOrNull(i + 1) ?: break); i += 2 }
                'D' -> { result += FileChange(FileChange.Kind.DELETED, parts.getOrNull(i + 1) ?: break); i += 2 }
                else -> { result += FileChange(FileChange.Kind.MODIFIED, parts.getOrNull(i + 1) ?: break); i += 2 }   // M, T, U
            }
        }
        return result
    }

    /** `git ls-files --others --exclude-standard -z`. */
    fun untracked(output: String): List<FileChange> =
        output.split('\u0000').filter { it.isNotEmpty() }.map { FileChange(FileChange.Kind.UNTRACKED, it) }
}

/** What to compare a worktree's files with. */
sealed interface CompareWith {
    /** Uncommitted changes: staged, unstaged and untracked. */
    data object Head : CompareWith
    /** Everything the branch changed since it left [base] (commits plus uncommitted work). */
    data class Base(val base: String) : CompareWith
}

/**
 * A worktree's changed files against a resolved commit. [baseRef] is the ref whose merge-base was used when comparing
 * with the base (it may be the base's remote copy), null for uncommitted changes.
 */
data class WorktreeChanges(val worktree: Path, val commit: String, val files: List<FileChange>, val baseRef: String? = null)

suspend fun WorktreeOps.changes(worktree: Path, against: CompareWith, git: GitCli = GitCli()): WorktreeChanges {
    var baseRef: String? = null
    val ref = when (against) {
        CompareWith.Head -> "HEAD"
        is CompareWith.Base -> forkPoint(worktree, against.base, git).also { baseRef = it.first }.second
    }
    val commit = git.run(worktree, "rev-parse", "--verify", "$ref^{commit}").orThrow().stdout.trim()
    // Working tree (staged and unstaged) against the commit; untracked files listed separately.
    val tracked = NameStatusParser.parse(git.run(worktree, "diff", "--name-status", "-z", "-M", commit, "--").orThrow().stdout)
    val untracked = NameStatusParser.untracked(git.run(worktree, "ls-files", "--others", "--exclude-standard", "-z").orThrow().stdout)
    return WorktreeChanges(worktree, commit, (tracked + untracked).sortedBy { it.path }, baseRef)
}

/**
 * Where the branch left [base]: the newest merge-base of HEAD with [base] or the base's other copy (a local branch's
 * upstream, or `origin/<base>`; for `origin/x`, local `x`). A stale local `main` would otherwise put the merge-base
 * far back once the branch has merged or rebased onto a newer `origin/main`, and every change `main` gained since
 * would show as the branch's. Returns the ref used and the merge-base commit.
 */
internal suspend fun forkPoint(worktree: Path, base: String, git: GitCli = GitCli()): Pair<String, String> {
    val candidates = linkedSetOf(base)
    git.run(worktree, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "$base@{upstream}").takeIf { it.ok }
        ?.stdout?.trim()?.takeIf { it.isNotEmpty() }?.let(candidates::add)
    if (base.startsWith("origin/")) candidates += base.removePrefix("origin/") else candidates += "origin/$base"
    val bases = candidates.mapNotNull { ref ->
        git.run(worktree, "merge-base", ref, "HEAD").takeIf { it.ok }?.stdout?.trim()?.takeIf { it.isNotEmpty() }?.let { ref to it }
    }
    if (bases.isEmpty()) return base to git.run(worktree, "merge-base", base, "HEAD").orThrow().stdout.trim()
    // All are ancestors of HEAD; the newest is the one every other is an ancestor of.
    return bases.firstOrNull { (_, mb) -> bases.all { (_, other) -> other == mb || git.run(worktree, "merge-base", "--is-ancestor", other, mb).ok } }
        ?: bases.first()
}

/**
 * A file's bytes at [commit] (`git show <commit>:<path>`), or null if it didn't exist there. Blocking:
 * called by the diff viewer on a background thread when it needs the content.
 */
fun blobAt(worktree: Path, commit: String, path: String, executable: String = "git"): ByteArray? {
    val process = ProcessBuilder(executable, "show", "$commit:$path")
        .directory(worktree.toFile())
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .also { it.environment()["GIT_TERMINAL_PROMPT"] = "0" }
        .start()
    process.outputStream.close()
    val bytes = process.inputStream.use { it.readBytes() }
    if (!process.waitFor(30, TimeUnit.SECONDS)) { process.destroy(); return null }
    return if (process.exitValue() == 0) bytes else null
}
