package com.pynapli.server.messaging

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * MC-VO: one view-once open at a time per (viewer, message) on this instance. An open reads the whole photo into
 * memory before its claim, so without this a burst of parallel opens of one photo would each hold a copy. A second
 * open waits for the first, then finds it opened: inside the grace it re-reads once, after it is refused before any
 * read. Entries leave the map with their last holder, so it never grows past the opens in flight. Per instance;
 * the request limit (RateLimitedAction.VIEW_ONCE_OPEN) bounds the rest.
 */
internal class ViewOnceOpenGate {
    private class Entry(
        val mutex: Mutex = Mutex(),
        var holders: Int = 0,
    )

    private val entries = HashMap<Pair<UUID, UUID>, Entry>()

    suspend fun <T> withOpen(
        userId: UUID,
        messageId: UUID,
        block: suspend () -> T,
    ): T {
        val key = userId to messageId
        val entry = synchronized(entries) { entries.getOrPut(key) { Entry() }.also { it.holders += 1 } }
        try {
            return entry.mutex.withLock { block() }
        } finally {
            synchronized(entries) {
                entry.holders -= 1
                if (entry.holders == 0) entries.remove(key)
            }
        }
    }

    /** Opens in flight or waiting, for tests. */
    fun inFlight(): Int = synchronized(entries) { entries.values.sumOf { it.holders } }
}
