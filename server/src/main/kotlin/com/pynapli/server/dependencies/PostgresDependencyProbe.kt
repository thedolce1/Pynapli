package com.pynapli.server.dependencies

import com.pynapli.shared.network.dto.DependencyHealthDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class PostgresDependencyProbe(
    private val database: Database,
) : DependencyProbe {
    override val name: String = "postgres"
    private val logger = LoggerFactory.getLogger(PostgresDependencyProbe::class.java)

    override suspend fun check(): DependencyHealthDto =
        withContext(Dispatchers.IO) {
            runCatching {
                database.dataSource.connection.use { connection ->
                    connection.prepareStatement("SELECT 1").use { statement ->
                        statement.executeQuery().use { resultSet ->
                            resultSet.next()
                        }
                    }
                }
            }.fold(
                onSuccess = { DependencyHealthDto(name = name, status = "ok") },
                onFailure = { error ->
                    // Server-side only: driver messages can name internal hosts, ports and users (SEC-2).
                    logger.warn("Postgres health probe failed", error)
                    DependencyHealthDto(name = name, status = "failed")
                },
            )
        }

    override fun close() {
        // Database lifecycle is owned by ServerDependencies.
    }
}
