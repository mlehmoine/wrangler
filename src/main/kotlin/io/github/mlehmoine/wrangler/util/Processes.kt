package io.github.mlehmoine.wrangler.util

import java.util.concurrent.TimeUnit

object Processes {
    /** Stops [process] and everything it started: politely, then by force after three seconds. */
    fun killTree(process: Process) {
        val handle = process.toHandle()
        handle.descendants().forEach { it.destroy() }
        handle.destroy()
        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            handle.descendants().forEach { it.destroyForcibly() }
            handle.destroyForcibly()
        }
    }
}
