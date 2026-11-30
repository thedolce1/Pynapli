package com.pynapli.server.location

import com.pynapli.shared.core.config.LegalLinks
import java.util.Locale

/**
 * G3-F "Pick a destination on a live map": where the picker's search answers come from. A port, so
 * the endpoint and the client stay the same whichever source backs it: today the packaged GeoNames
 * directory ([DirectoryPlaceSearchProvider]); later perhaps a self-hosted Photon or a commercial
 * geocoder, added as another implementation with no client change.
 *
 * Contract for every implementation:
 * - Only the typed text (and, for providers that bill by session, the client's random session token)
 *   may leave the server. Never the account, the device, or any location of the viewer.
 * - The typed text is never logged or stored.
 * - A suggestion either carries its point already ([PlaceCandidate.latitude]/[PlaceCandidate.longitude],
 *   as the directory and Photon do) or only an id that [resolve] turns into one (as Google does).
 */
interface PlaceSearchProvider {
    /** Text the client must show with this provider's results (licence or attribution), if any. */
    val attribution: String?

    /** Up to [limit] places for [query], best first; empty on any failure. */
    suspend fun search(
        query: String,
        sessionToken: String?,
        limit: Int,
    ): List<PlaceCandidate>

    /** The place behind [placeId] from an earlier [search]; null when unknown. */
    suspend fun resolve(
        placeId: String,
        sessionToken: String?,
    ): PlaceCandidate?
}

/**
 * One place a provider found. [name] is what the picker lists first (a city, or for a venue-capable
 * provider the venue); [locality] is the city-level name the server may label a destination with.
 * Coordinates are raw here and snapped to the 0.01-degree cell before they leave the server.
 */
data class PlaceCandidate(
    val placeId: String,
    val name: String,
    val locality: String?,
    val region: String?,
    val countryCode: String?,
    val latitude: Double?,
    val longitude: Double?,
    val secondaryText: String? = null,
)

/**
 * The default provider: the packaged GeoNames travel directory (`travel_places`, cities and postal
 * centroids), so search works with no third-party service, no key and no per-call bill.
 *
 * Matching (forgiving rather than fuzzy):
 * - A US ZIP or Canadian postal code searches postal centroids, as the Travel search does.
 * - Otherwise the words are tried as a city-name prefix, longest first, with any words left over
 *   matching the region or country ("las vegas nev", "london ca", "toronto on").
 * - Leading words that are not a place are skipped, so "Xclub Etobicoke" finds Etobicoke: the pin
 *   is then nudged onto the venue on the map.
 * - With nothing found, one typo is forgiven in the first word (two for longer words).
 * Results keep the directory's order: largest population first.
 */
class DirectoryPlaceSearchProvider(
    private val repository: TravelPlaceRepository,
) : PlaceSearchProvider {
    override val attribution: String = LegalLinks.GEONAMES_ATTRIBUTION

    override suspend fun search(
        query: String,
        sessionToken: String?,
        limit: Int,
    ): List<PlaceCandidate> {
        val text = query.trim()
        if (US_ZIP_PATTERN.matches(text)) return repository.searchPostal(text, limit).map { it.toCandidate() }
        if (CA_POSTAL_PATTERN.matches(text)) return repository.searchPostal(text.take(3), limit).map { it.toCandidate() }
        // The whole query as typed first, exactly as the Travel search does ("St. John's", "Winston-Salem").
        if (text.length >= MIN_NAME_LENGTH) {
            val asTyped = repository.searchCities(text, limit)
            if (asTyped.isNotEmpty()) return asTyped.map { it.toCandidate() }
        }
        val words = words(text)
        if (words.isEmpty()) return emptyList()
        // Skip leading words that aren't a place ("Xclub Etobicoke"), then try the longest name first.
        for (start in words.indices) {
            for (end in words.size downTo start + 1) {
                val name = words.subList(start, end).joinToString(" ")
                if (name.length < MIN_NAME_LENGTH) continue
                val rest = words.subList(end, words.size)
                val matched =
                    repository
                        .searchCities(name, CANDIDATE_LIMIT)
                        .filter { place -> rest.all { word -> place.matchesRegionOrCountry(word) } }
                if (matched.isNotEmpty()) return matched.take(limit).map { it.toCandidate() }
            }
        }
        return forgivingOneTypo(words.first(), limit)
    }

    override suspend fun resolve(
        placeId: String,
        sessionToken: String?,
    ): PlaceCandidate? {
        val match = PLACE_ID_PATTERN.matchEntire(placeId) ?: return null
        val latitude = match.groupValues[1].toDoubleOrNull() ?: return null
        val longitude = match.groupValues[2].toDoubleOrNull() ?: return null
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        return repository.nearestPlace(latitude, longitude, RESOLVE_MATCH_DEGREES)?.toCandidate()
    }

    private suspend fun forgivingOneTypo(
        word: String,
        limit: Int,
    ): List<PlaceCandidate> {
        if (word.length < MIN_TYPO_WORD_LENGTH) return emptyList()
        val allowed = if (word.length <= LONG_WORD_LENGTH) 1 else 2
        return repository
            .searchCities(word.take(TYPO_PREFIX_LENGTH), TYPO_CANDIDATE_LIMIT)
            .filter { place ->
                val firstWord = words(place.name).firstOrNull() ?: return@filter false
                editDistance(firstWord, word) <= allowed
            }.take(limit)
            .map { it.toCandidate() }
    }

    private fun TravelPlaceRecord.matchesRegionOrCountry(word: String): Boolean =
        countryCode.equals(word, ignoreCase = true) ||
            region?.let { words(it).any { regionWord -> regionWord.startsWith(word) } } == true

    private fun TravelPlaceRecord.toCandidate(): PlaceCandidate {
        val label = listOfNotNull(region, countryCode).joinToString(", ")
        return PlaceCandidate(
            placeId = "dir:${coordinate(latitude)},${coordinate(longitude)}",
            name = if (kind == "postal" && postalCode != null) "$postalCode · $name" else name,
            locality = name,
            region = region,
            countryCode = countryCode,
            latitude = latitude,
            longitude = longitude,
            secondaryText = label.ifEmpty { null },
        )
    }

    companion object {
        private const val MIN_NAME_LENGTH = 2
        private const val CANDIDATE_LIMIT = 40
        private const val MIN_TYPO_WORD_LENGTH = 4
        private const val LONG_WORD_LENGTH = 6
        private const val TYPO_PREFIX_LENGTH = 2
        private const val TYPO_CANDIDATE_LIMIT = 200
        private const val MAX_WORDS = 4

        // A directory id is the place's own stored point; resolving finds that row again.
        private const val RESOLVE_MATCH_DEGREES = 0.0005
        private val PLACE_ID_PATTERN = Regex("dir:(-?\\d{1,3}\\.\\d{1,6}),(-?\\d{1,3}\\.\\d{1,6})")
        private val US_ZIP_PATTERN = Regex("\\d{3,5}")
        private val CA_POSTAL_PATTERN = Regex("[A-Za-z]\\d[A-Za-z](\\s?\\d[A-Za-z]\\d)?")
        private val SEPARATORS = Regex("[\\s,]+")

        private fun coordinate(value: Double): String = String.format(Locale.ROOT, "%.5f", value)

        internal fun words(text: String): List<String> =
            text
                .lowercase(Locale.ROOT)
                .split(SEPARATORS)
                // Periods stay ("st." must still prefix "St. Louis"); stray quotes and dashes go.
                .map { it.trim('-', '\'') }
                .filter { it.isNotEmpty() }
                .take(MAX_WORDS)

        /** Levenshtein distance, for single words only (both short). */
        internal fun editDistance(
            a: String,
            b: String,
        ): Int {
            var previous = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val current = IntArray(b.length + 1)
                current[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
                }
                previous = current
            }
            return previous[b.length]
        }
    }
}
