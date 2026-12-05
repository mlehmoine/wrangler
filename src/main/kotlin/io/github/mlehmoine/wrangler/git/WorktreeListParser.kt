package io.github.mlehmoine.wrangler.git

/** One entry of `git worktree list --porcelain`. */
data class WorktreeInfo(
    val path: String,
    val head: String?,
    /** Short branch name (`refs/heads/` stripped), null when detached or bare. */
    val branch: String?,
    val bare: Boolean = false,
    val detached: Boolean = false,
    val locked: Boolean = false,
    val lockedReason: String? = null,
    val prunable: Boolean = false,
    val prunableReason: String? = null,
)

object WorktreeListParser {
    fun parse(output: String): List<WorktreeInfo> {
        val result = mutableListOf<WorktreeInfo>()
        var cur: WorktreeInfo? = null
        for (line in output.lineSequence()) {
            if (line.isBlank()) {
                cur?.let(result::add); cur = null; continue
            }
            val key = line.substringBefore(' ')
            val value = if (line.length > key.length) line.substring(key.length + 1) else null
            if (key == "worktree") {
                cur?.let(result::add)
                cur = WorktreeInfo(path = value.orEmpty(), head = null, branch = null)
                continue
            }
            val c = cur ?: continue
            cur = when (key) {
                "HEAD" -> c.copy(head = value)
                "branch" -> c.copy(branch = value?.removePrefix("refs/heads/"))
                "bare" -> c.copy(bare = true)
                "detached" -> c.copy(detached = true)
                "locked" -> c.copy(locked = true, lockedReason = value)
                "prunable" -> c.copy(prunable = true, prunableReason = value)
                else -> c
            }
        }
        cur?.let(result::add)
        return result
    }
}
