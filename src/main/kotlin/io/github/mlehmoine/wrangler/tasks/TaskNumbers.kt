package io.github.mlehmoine.wrangler.tasks

/** `WRANGLER_TASK_NUMBER` (DESIGN §3.7): smallest positive integer not used by a live task. */
object TaskNumbers {
    fun next(inUse: Collection<Int>): Int {
        val used = inUse.toHashSet()
        var n = 1
        while (n in used) n++
        return n
    }
}
