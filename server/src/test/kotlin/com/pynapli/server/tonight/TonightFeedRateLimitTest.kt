package com.pynapli.server.tonight

import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.testsupport.CountingRateLimitRepository
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** SEC-5 (#41): the Tonight feed spends TONIGHT_FEED_QUERY (720 an hour per user), checked before any query. */
class TonightFeedRateLimitTest {
    private val viewer = UUID.fromString("00000000-0000-0000-0000-00000000f541")
    private val key = "pynapli:rate:${RateLimitedAction.TONIGHT_FEED_QUERY}:$viewer"

    @Test
    fun aFeedLoadPastTheHourlyBudgetIsRefusedBeforeAnyQuery() =
        runBlocking {
            val counters = CountingRateLimitRepository()
            counters.counts[key] = 720
            // A strict mock: any repository call would throw MockKException instead of RATE_LIMITED.
            val repository = mockk<TonightFeedRepository>()
            val service = TonightFeedService(repository = repository, rateLimitService = RateLimitService(counters))

            val error =
                assertFailsWith<TonightSessionException> {
                    service.feed(viewer, radiusMeters = 10_000, intent = null, limit = 50)
                }

            assertEquals("RATE_LIMITED", error.code)
            assertEquals(721L, counters.counts[key])
        }
}
