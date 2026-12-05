package io.github.mlehmoine.wrangler.git

/** One path from `git status --porcelain=v1 -z`. */
data class StatusEntry(val index: Char, val worktree: Char, val path: String) {
    val untracked get() = index == '?' && worktree == '?'
}

data class WorkingTreeStatus(val entries: List<StatusEntry>) {
    /** Modified, staged, or untracked (non-ignored) files — the uncommitted-work check of DESIGN §3.6. */
    val hasUncommittedWork get() = entries.isNotEmpty()
}

object GitStatusParser {
    /** Parses NUL-separated porcelain v1 output. Ignored files (`!!`) are skipped. */
    fun parse(output: String): WorkingTreeStatus {
        val fields = output.split('\u0000')
        val entries = mutableListOf<StatusEntry>()
        var i = 0
        while (i < fields.size) {
            val f = fields[i]
            if (f.length < 4) { i++; continue }
            val x = f[0]; val y = f[1]
            val path = f.substring(3)
            if (!(x == '!' && y == '!')) entries += StatusEntry(x, y, path)
            // Renames/copies, staged or in the worktree, carry the original path in the next field.
            i += if (x in "RC" || y in "RC") 2 else 1
        }
        return WorkingTreeStatus(entries)
    }
}
