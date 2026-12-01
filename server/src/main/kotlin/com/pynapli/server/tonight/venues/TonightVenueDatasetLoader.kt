package com.pynapli.server.tonight.venues

import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.time.Clock
import java.util.zip.GZIPInputStream

/**
 * Loads the packaged OpenStreetMap `amenity=swingerclub` dataset into `tonight_venues` at startup
 * (PLAYING_TONIGHT_SPEC "Venue check-in (T4)"). Modelled on the travel place loader: the resource's
 * first line is a `#pynapli-tonight-venues version=...` header, and a version already recorded in
 * `tonight_venues_dataset` is skipped. Unlike the travel loader it UPSERTS, never replaces, so admin
 * decisions survive a new dataset (see [TonightVenueRepository.upsertOsmDataset]).
 *
 * No resource ships in the repository: until `scripts/generate-tonight-venues.sh` has been run and its
 * output committed, the loader finds nothing and skips quietly. Admin-added venues work either way.
 *
 * Venue data (c) OpenStreetMap contributors, ODbL (docs/THIRD_PARTY_DATA.md).
 */
class TonightVenueDatasetLoader internal constructor(
    private val repository: TonightVenueRepository,
    private val resourcePath: String = DEFAULT_RESOURCE,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun loadIfStale() {
        val stream = javaClass.classLoader.getResourceAsStream(resourcePath)
        if (stream == null) {
            logger.info("Tonight venue dataset resource is absent; skipping (admin-added venues only).")
            return
        }
        stream.use { load(GZIPInputStream(it)) }
    }

    /** Reads a decompressed dataset ([loadIfStale], and tests). Returns null when it was skipped. */
    internal fun load(input: InputStream): TonightVenueUpsertSummary? =
        BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
            val header = reader.readLine()
            if (header == null) {
                logger.warn("Tonight venue dataset resource is empty; skipping.")
                return null
            }
            val version = VERSION_PATTERN.find(header)?.groupValues?.get(1)
            if (version == null) {
                logger.warn("Tonight venue dataset header has no version marker; skipping.")
                return null
            }
            runBlocking {
                if (repository.loadedDatasetVersion() == version) {
                    logger.info("Tonight venue dataset {} already loaded; skipping.", version)
                    return@runBlocking null
                }
                val rows = reader.lineSequence().mapNotNull { line -> parseRow(line) }.toList()
                // Null when another instance loaded this version while we waited for the lock.
                val summary = repository.upsertOsmDataset(version, rows, clock.instant()) ?: return@runBlocking null
                logger.info(
                    "Loaded Tonight venue dataset {}: {} rows, {} new, {} changed, {} nudged, {} missing, {} back.",
                    version,
                    rows.size,
                    summary.inserted,
                    summary.changed,
                    summary.nudged,
                    summary.missing,
                    summary.reappeared,
                )
                summary
            }
        }

    companion object {
        const val DEFAULT_RESOURCE = "tonight/tonight_venues.tsv.gz"
        private val VERSION_PATTERN = Regex("version=(\\S+)")
        private val OSM_TYPES = setOf("node", "way", "relation")
        private val logger = LoggerFactory.getLogger(TonightVenueDatasetLoader::class.java)

        /** Columns: osm_type, osm_id, name, latitude, longitude. Unnamed or malformed rows are dropped. */
        internal fun parseRow(line: String): TonightVenueDatasetRow? {
            if (line.isBlank() || line.startsWith("#")) return null
            val fields = line.split('\t')
            if (fields.size < 5) return null
            val osmType = fields[0].trim().takeIf { it in OSM_TYPES } ?: return null
            val osmId = fields[1].trim().toLongOrNull()?.takeIf { it > 0 } ?: return null
            val name =
                unescapeTsv(fields[2])
                    .trim()
                    .take(TonightVenueRules.MAX_VENUE_NAME_LENGTH)
                    .takeIf { it.isNotEmpty() } ?: return null
            val latitude = fields[3].trim().toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
            val longitude = fields[4].trim().toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
            return TonightVenueDatasetRow(osmType, osmId, name, latitude, longitude)
        }

        /** Undoes jq's `@tsv` escapes (`\\`, `\t`, `\n`, `\r`); a control character becomes a space. */
        internal fun unescapeTsv(field: String): String {
            if ('\\' !in field) return field
            val out = StringBuilder(field.length)
            var index = 0
            while (index < field.length) {
                val c = field[index]
                if (c == '\\' && index + 1 < field.length) {
                    when (field[index + 1]) {
                        '\\' -> out.append('\\')
                        't', 'n', 'r' -> out.append(' ')
                        else -> out.append(c).append(field[index + 1])
                    }
                    index += 2
                } else {
                    out.append(c)
                    index++
                }
            }
            return out.toString()
        }
    }
}
