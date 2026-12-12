package com.pynapli.server.dependencies

import com.pynapli.server.realtime.RealtimeRelay
import com.pynapli.server.realtime.RedisRealtimeRelay
import io.lettuce.core.RedisClient
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands
import io.lettuce.core.api.sync.RedisCommands

class RedisCache(
    private val settings: RedisConnectionSettings,
) : AutoCloseable {
    /** Tests and tools: a plain URL, no AUTH or custom CA. */
    constructor(redisUrl: String) : this(RedisConnectionSettings(redisUrl))

    private val client: RedisClient = settings.createClient()
    private val connection: StatefulRedisConnection<String, String> = client.connect()

    val commands: RedisCommands<String, String>
        get() = connection.sync()

    /**
     * The same connection, async: for callers that must bound their own wait (rate limiting, SEC-6
     * review). A sync call blocks its thread for Lettuce's 60 s default while Redis is unreachable.
     */
    val asyncCommands: RedisAsyncCommands<String, String>
        get() = connection.async()

    /**
     * S2-5: the Swipe candidate pool's own connection (opened on first use), so its large values never
     * queue presence, nonce or rate-limit commands behind them; callers bound every wait themselves.
     */
    private val poolConnection = lazy { client.connect() }
    val swipePoolCommands: RedisAsyncCommands<String, String> get() = poolConnection.value.async()

    /** Carries realtime deltas between API replicas (own pub/sub connections, opened on first use). */
    private val relay = lazy { RedisRealtimeRelay(settings) }
    val realtimeRelay: RealtimeRelay get() = relay.value

    override fun close() {
        if (relay.isInitialized()) runCatching { relay.value.close() }
        if (poolConnection.isInitialized()) runCatching { poolConnection.value.close() }
        connection.close()
        client.shutdown()
    }
}
