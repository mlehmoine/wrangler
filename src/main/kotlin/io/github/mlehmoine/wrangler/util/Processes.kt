package io.github.mlehmoine.wrangler.util

import java.util.concurrent.TimeUnit

object Processes {
    /** Stops [process] and everything it started: politely, then by force after three seconds. */
    fun killTree(process: Process) = finish(process, signal(process))

    /**
     * Asks [process] and its descendants to stop, without waiting. Returns the descendants as they were: once the
     * process has exited, its children are re-parented and can't be found from it any more.
     */
    fun signal(process: Process): List<ProcessHandle> {
        val tree = process.toHandle().descendants().toList()
        tree.forEach { it.destroy() }
        process.destroy()
        return tree
    }

    /** After [signal]: waits up to three seconds, then forces whatever of [process] and [tree] is still running. */
    fun finish(process: Process, tree: List<ProcessHandle>) {
        process.waitFor(3, TimeUnit.SECONDS)
        tree.filter { it.isAlive }.forEach { it.destroyForcibly() }
        if (process.isAlive) process.destroyForcibly()
    }

    /** Waits up to [graceMs] for [handles] (already asked to stop) to exit, then forces whatever is still running. */
    fun forceAfter(handles: List<ProcessHandle>, graceMs: Long) {
        val deadline = System.currentTimeMillis() + graceMs
        for (h in handles) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            runCatching { h.onExit().get(left, TimeUnit.MILLISECONDS) }
        }
        handles.filter { it.isAlive }.forEach { it.destroyForcibly() }
    }
}
