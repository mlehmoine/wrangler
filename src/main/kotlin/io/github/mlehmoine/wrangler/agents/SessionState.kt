package io.github.mlehmoine.wrangler.agents

/** Session state machine (DESIGN §5.1), derived purely from events — never from timers or output scraping. */
sealed interface SessionState {
    data object NotStarted : SessionState
    data object Starting : SessionState
    data object Working : SessionState
    data object AwaitingPermission : SessionState
    /** Turn complete, waiting for your next prompt. */
    data object Idle : SessionState
    data class Ended(val reason: EndReason, val message: String?) : SessionState

    val running get() = this is Starting || this is Working || this is AwaitingPermission || this is Idle
    val busy get() = this is Working || this is AwaitingPermission || this is Starting

    companion object {
        /** Folds [events] (one session, or several consecutive ones) into the current state. */
        fun of(events: List<AgentEvent>, initial: SessionState = NotStarted): SessionState =
            Fold(initial).also { f -> events.forEach(f::add) }.state
    }

    /** The fold, one event at a time, for a live chat. */
    class Fold(var state: SessionState = NotStarted) {
        private val pendingPermissions = mutableSetOf<String>()

        fun add(e: AgentEvent) {
            state = when (e) {
                is AgentEvent.SessionStarted -> { pendingPermissions.clear(); Idle }
                is AgentEvent.TurnStarted -> Working
                is AgentEvent.PermissionRequested -> { pendingPermissions += e.requestId; AwaitingPermission }
                is AgentEvent.PermissionResolved -> {
                    pendingPermissions -= e.requestId
                    if (state is AwaitingPermission && pendingPermissions.isEmpty()) Working else state
                }
                is AgentEvent.TurnEnded -> { pendingPermissions.clear(); if (state is Ended) state else Idle }
                is AgentEvent.SessionEnded -> { pendingPermissions.clear(); Ended(e.reason, e.message) }
                else -> state
            }
        }
    }
}
