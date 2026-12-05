package io.github.mlehmoine.wrangler.tasks

import io.github.mlehmoine.wrangler.tickets.Ticket

/** Everything derived from the single "Task" input in the New Task dialog (DESIGN §3.1). */
data class TaskNaming(
    val name: String,
    val slug: String,
    /** Lowercased ticket id (`eng-123`), empty for plain-text tasks. */
    val ticketIdToken: String,
    /** Slugged title without the ticket id. */
    val titleToken: String,
    val ticket: Ticket?,
) {
    companion object {
        fun derive(input: String, ticket: Ticket?): TaskNaming {
            if (ticket != null) {
                val name = listOf(ticket.id, ticket.title).filter { it.isNotBlank() }.joinToString(" ")
                val idToken = Slug.of(ticket.id)
                val titleToken = Slug.of(ticket.title)
                val slug = Slug.of(listOf(ticket.id, ticket.title).filter { it.isNotBlank() }.joinToString(" "))
                return TaskNaming(name, slug, idToken, titleToken, ticket)
            }
            val name = input.trim().replace(Regex("\\s+"), " ")
            val slug = Slug.of(name)
            return TaskNaming(name, slug, "", slug, null)
        }
    }
}
