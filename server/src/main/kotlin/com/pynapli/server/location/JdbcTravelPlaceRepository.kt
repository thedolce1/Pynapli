package com.pynapli.server.location

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.withConnection
import java.sql.ResultSet
import javax.sql.DataSource

class JdbcTravelPlaceRepository(
    private val dataSource: DataSource,
) : TravelPlaceRepository {
    override suspend fun searchCities(
        namePrefix: String,
        limit: Int,
    ): List<TravelPlaceRecord> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT kind, country_code, postal_code, name, region, latitude, longitude
                    FROM travel_places
                    WHERE kind = 'city'
                      AND lower(ascii_name) LIKE lower(?) || '%' ESCAPE '\'
                    ORDER BY population DESC, name ASC
                    LIMIT ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, likePrefixLiteral(namePrefix))
                    statement.setInt(2, limit)
                    statement.executeQuery().use { rs -> rs.readPlaces() }
                }
        }

    override suspend fun nearestCountryCode(
        latitude: Double,
        longitude: Double,
    ): String? =
        dataSource.withConnection { connection ->
            // A bounding box keeps this to the rows near the point; the planar ordering inside it is
            // close enough to pick a country. Rare call (only when Travel mode is set).
            connection
                .prepareStatement(
                    """
                    SELECT country_code
                    FROM travel_places
                    WHERE kind = 'city'
                      AND latitude BETWEEN ? AND ?
                      AND longitude BETWEEN ? AND ?
                    ORDER BY (latitude - ?) * (latitude - ?)
                           + ((longitude - ?) * cos(radians(?))) * ((longitude - ?) * cos(radians(?)))
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setDouble(1, latitude - NEAREST_COUNTRY_BOX_DEGREES)
                    statement.setDouble(2, latitude + NEAREST_COUNTRY_BOX_DEGREES)
                    statement.setDouble(3, longitude - NEAREST_COUNTRY_BOX_DEGREES)
                    statement.setDouble(4, longitude + NEAREST_COUNTRY_BOX_DEGREES)
                    statement.setDouble(5, latitude)
                    statement.setDouble(6, latitude)
                    statement.setDouble(7, longitude)
                    statement.setDouble(8, latitude)
                    statement.setDouble(9, longitude)
                    statement.setDouble(10, latitude)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                }
        }

    override suspend fun nearestPlace(
        latitude: Double,
        longitude: Double,
        maxDegrees: Double,
    ): TravelPlaceRecord? = nearest(latitude, longitude, maxDegrees, citiesOnly = false)

    override suspend fun nearestCity(
        latitude: Double,
        longitude: Double,
        maxDegrees: Double,
    ): TravelPlaceRecord? = nearest(latitude, longitude, maxDegrees, citiesOnly = true)

    private suspend fun nearest(
        latitude: Double,
        longitude: Double,
        maxDegrees: Double,
        citiesOnly: Boolean,
    ): TravelPlaceRecord? =
        dataSource.withConnection { connection ->
            // Same bounding box + planar ordering as nearestCountryCode; every kind unless citiesOnly.
            val kindFilter = if (citiesOnly) "AND kind = 'city'" else ""
            connection
                .prepareStatement(
                    """
                    SELECT kind, country_code, postal_code, name, region, latitude, longitude
                    FROM travel_places
                    WHERE latitude BETWEEN ? AND ? $kindFilter
                      AND longitude BETWEEN ? AND ?
                    ORDER BY (latitude - ?) * (latitude - ?)
                           + ((longitude - ?) * cos(radians(?))) * ((longitude - ?) * cos(radians(?)))
                    LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setDouble(1, latitude - maxDegrees)
                    statement.setDouble(2, latitude + maxDegrees)
                    statement.setDouble(3, longitude - maxDegrees)
                    statement.setDouble(4, longitude + maxDegrees)
                    statement.setDouble(5, latitude)
                    statement.setDouble(6, latitude)
                    statement.setDouble(7, longitude)
                    statement.setDouble(8, latitude)
                    statement.setDouble(9, longitude)
                    statement.setDouble(10, latitude)
                    statement.executeQuery().use { rs -> rs.readPlaces().firstOrNull() }
                }
        }

    override suspend fun searchPostal(
        postalPrefix: String,
        limit: Int,
    ): List<TravelPlaceRecord> =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT kind, country_code, postal_code, name, region, latitude, longitude
                    FROM travel_places
                    WHERE kind = 'postal'
                      AND postal_code LIKE upper(?) || '%' ESCAPE '\'
                    ORDER BY postal_code ASC
                    LIMIT ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, likePrefixLiteral(postalPrefix))
                    statement.setInt(2, limit)
                    statement.executeQuery().use { rs -> rs.readPlaces() }
                }
        }

    override suspend fun loadedDatasetVersion(): String? =
        dataSource.withConnection { connection ->
            connection.prepareStatement("SELECT version FROM travel_places_dataset").use { statement ->
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString("version") else null }
            }
        }

    override suspend fun replaceDataset(
        version: String,
        rows: Sequence<TravelPlaceRow>,
    ): Int =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                connection.prepareStatement("DELETE FROM travel_places").use { it.executeUpdate() }
                var inserted = 0
                connection
                    .prepareStatement(
                        """
                        INSERT INTO travel_places (
                            kind, country_code, postal_code, name, ascii_name,
                            region, latitude, longitude, population
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { statement ->
                        var pending = 0
                        for (row in rows) {
                            statement.setString(1, row.kind)
                            statement.setString(2, row.countryCode)
                            statement.setString(3, row.postalCode)
                            statement.setString(4, row.name)
                            statement.setString(5, row.asciiName)
                            statement.setString(6, row.region)
                            statement.setDouble(7, row.latitude)
                            statement.setDouble(8, row.longitude)
                            statement.setLong(9, row.population)
                            statement.addBatch()
                            pending++
                            inserted++
                            if (pending == BATCH_SIZE) {
                                statement.executeBatch()
                                pending = 0
                            }
                        }
                        if (pending > 0) statement.executeBatch()
                    }
                connection
                    .prepareStatement(
                        """
                        INSERT INTO travel_places_dataset (singleton, version, loaded_at)
                        VALUES (TRUE, ?, now())
                        ON CONFLICT (singleton) DO UPDATE SET version = EXCLUDED.version, loaded_at = now()
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, version)
                        statement.executeUpdate()
                    }
                connection.commit()
                inserted
            }
        }

    private fun ResultSet.readPlaces(): List<TravelPlaceRecord> {
        val places = mutableListOf<TravelPlaceRecord>()
        while (next()) {
            places +=
                TravelPlaceRecord(
                    kind = getString("kind"),
                    countryCode = getString("country_code"),
                    postalCode = getString("postal_code"),
                    name = getString("name"),
                    region = getString("region"),
                    latitude = getDouble("latitude"),
                    longitude = getDouble("longitude"),
                )
        }
        return places
    }

    private companion object {
        private const val BATCH_SIZE = 1_000
    }
}

// About 200 km of latitude either side of the point.
private const val NEAREST_COUNTRY_BOX_DEGREES = 1.8

/**
 * [value] as a literal LIKE prefix (the queries say ESCAPE '\'): a typed "%" or "_" must match only
 * itself, never every place, so search can't be turned into a dump of the directory.
 */
internal fun likePrefixLiteral(value: String): String =
    value
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")
