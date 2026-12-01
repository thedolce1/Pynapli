package com.pynapli.server.tonight.checkin

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant
import java.util.Random
import java.util.UUID

/**
 * Per-venue crowd buckets, each held until a jittered refresh time (review 2026-12-01, T4b). The count
 * itself is viewer-independent; this makes it time-coarse too. Without it, arrivals showed only after
 * their jittered delay while every exit (check-out, pause, end, incognito, a stale report) moved the
 * bucket at once, so a viewer polling a bucket edge could line a disappearance up with one person
 * leaving. Each venue's snapshot lives [MIN_HOLD]..[MAX_HOLD] from when it was taken, then is recomputed
 * on the next read. Per server instance (bounded by the number of venues); the residual across
 * replicas is recorded in the spec.
 */
internal class TonightCrowdSnapshot(
    private val random: Random,
) {
    private data class Entry(
        val bucket: String?,
        val refreshAt: Instant,
    )

    private val mutex = Mutex()
    private val entries = HashMap<UUID, Entry>()

    /**
     * Buckets for [venueIds] at [now]; venues with no snapshot or an expired one are recomputed through
     * [compute] (given only those venues; venues it leaves out have no crowd).
     */
    suspend fun read(
        venueIds: List<UUID>,
        now: Instant,
        compute: suspend (List<UUID>) -> Map<UUID, String>,
    ): Map<UUID, String> =
        mutex.withLock {
            val stale = venueIds.distinct().filter { id -> entries[id]?.refreshAt?.isAfter(now) != true }
            if (stale.isNotEmpty()) {
                val fresh = compute(stale)
                stale.forEach { id -> entries[id] = Entry(bucket = fresh[id], refreshAt = now.plus(hold())) }
            }
            venueIds.mapNotNull { id -> entries[id]?.bucket?.let { id to it } }.toMap()
        }

    private fun hold(): Duration = MIN_HOLD.plusSeconds(random.nextInt((MAX_HOLD.seconds - MIN_HOLD.seconds).toInt() + 1).toLong())

    companion object {
        val MIN_HOLD: Duration = Duration.ofMinutes(10)
        val MAX_HOLD: Duration = Duration.ofMinutes(20)
    }
}
