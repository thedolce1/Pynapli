package com.pynapli.server.messaging

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** MC-VO: parallel opens of one photo by one viewer run one at a time, so the bytes are held once. */
class ViewOnceOpenGateTest {
    private val viewer = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
    private val photo = UUID.fromString("00000000-0000-0000-0000-0000000000b1")

    @Test
    fun opensOfTheSamePhotoByTheSameViewerNeverOverlap() =
        runBlocking<Unit> {
            val gate = ViewOnceOpenGate()
            val inside = AtomicInteger()
            val most = AtomicInteger()
            val release = CompletableDeferred<Unit>()

            val opens =
                (1..5).map {
                    async(Dispatchers.Default) {
                        gate.withOpen(viewer, photo) {
                            most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
                            release.await()
                            inside.decrementAndGet()
                        }
                    }
                }
            while (gate.inFlight() < 5) yield()
            release.complete(Unit)
            opens.forEach { it.await() }

            assertEquals(1, most.get(), "one read in flight at a time")
            assertEquals(0, gate.inFlight(), "entries leave with their last holder")
        }

    @Test
    fun otherPhotosAndOtherViewersAreNotHeldBack() =
        runBlocking<Unit> {
            val gate = ViewOnceOpenGate()
            val release = CompletableDeferred<Unit>()
            val held = async(Dispatchers.Default) { gate.withOpen(viewer, photo) { release.await() } }
            while (gate.inFlight() < 1) yield()

            assertEquals("other photo", gate.withOpen(viewer, UUID.randomUUID()) { "other photo" })
            assertEquals("other viewer", gate.withOpen(UUID.randomUUID(), photo) { "other viewer" })

            release.complete(Unit)
            held.await()
        }
}
