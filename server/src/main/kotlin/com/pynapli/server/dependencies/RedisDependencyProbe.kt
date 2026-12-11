package com.pynapli.server.dependencies

import com.pynapli.shared.network.dto.DependencyHealthDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class RedisDependencyProbe(
    private val redisCache: RedisCache,
) : DependencyProbe {
    override val name: String = "redis"
    private val logger = LoggerFactory.getLogger(RedisDependencyProbe::class.java)

    override suspend fun check(): DependencyHealthDto =
        withContext(Dispatchers.IO) {
            runCatching {
                redisCache.commands.ping()
            }.fold(
                onSuccess = { pong ->
                    DependencyHealthDto(name = name, status = if (pong == "PONG") "ok" else "failed")
                },
                onFailure = { error ->
                    // Server-side only: driver messages can name internal hosts, ports and users (SEC-2).
                    logger.warn("Redis health probe failed", error)
                    DependencyHealthDto(name = name, status = "failed")
                },
            )
        }

    override fun close() {
        // Redis lifecycle is owned by ServerDependencies.
    }
}
