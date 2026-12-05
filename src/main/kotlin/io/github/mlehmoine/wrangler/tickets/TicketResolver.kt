package io.github.mlehmoine.wrangler.tickets

import com.intellij.openapi.extensions.ExtensionPointName

/** A ticket recognised from a pasted URL (DESIGN §3.1). */
data class Ticket(
    /** As displayed, e.g. `ENG-123`. */
    val id: String,
    /** Human title, e.g. `Fix login redirect`; may be empty if the URL carries none. */
    val title: String,
    val url: String,
)

/** Extension point: turns a pasted URL into a [Ticket]. Must be fast and offline. */
interface TicketResolver {
    /** Returns null when [input] is not a URL this resolver understands. */
    fun resolve(input: String): Ticket?

    companion object {
        val EP_NAME: ExtensionPointName<TicketResolver> = ExtensionPointName.create("io.github.mlehmoine.wrangler.ticketResolver")

        fun resolveAny(input: String, resolvers: List<TicketResolver> = EP_NAME.extensionList): Ticket? =
            resolvers.firstNotNullOfOrNull { runCatching { it.resolve(input.trim()) }.getOrNull() }
    }
}
