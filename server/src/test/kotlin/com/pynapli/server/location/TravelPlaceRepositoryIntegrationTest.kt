package com.pynapli.server.location

import com.pynapli.server.testsupport.PynapliTestDatabase
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TravelPlaceRepositoryIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        fun fixtureRows(): Sequence<TravelPlaceRow> =
            sequenceOf(
                TravelPlaceRow("city", "US", null, "Las Vegas", "Las Vegas", "Nevada", 36.17497, -115.13722, 641_903),
                TravelPlaceRow("city", "US", null, "North Las Vegas", "North Las Vegas", "Nevada", 36.19886, -115.1175, 234_807),
                TravelPlaceRow("city", "PH", null, "Las Piñas", "Las Pinas", "Metro Manila", 14.45056, 120.98278, 590_000),
                TravelPlaceRow("city", "CA", null, "Toronto", "Toronto", "Ontario", 43.70011, -79.4163, 2_600_000),
                TravelPlaceRow("postal", "US", "89101", "Las Vegas", "Las Vegas", "NV", 36.1699, -115.1398, 0),
                TravelPlaceRow("postal", "US", "89102", "Las Vegas", "Las Vegas", "NV", 36.1452, -115.1838, 0),
                TravelPlaceRow("postal", "CA", "M5V", "Toronto (Entertainment District)", "Toronto", "ON", 43.6444, -79.3937, 0),
            )

        "dataset load is versioned and skip-aware, search is prefix + population ordered" {
            runBlocking {
                val repository = JdbcTravelPlaceRepository(dataSource)
                assertEquals(null, repository.loadedDatasetVersion())

                val inserted = repository.replaceDataset("fixture-v1", fixtureRows())
                assertEquals(7, inserted)
                assertEquals("fixture-v1", repository.loadedDatasetVersion())

                // Case-insensitive prefix match; biggest city first; ascii name matches accents.
                val cities = repository.searchCities("las", 8)
                assertEquals(listOf("Las Vegas", "Las Piñas"), cities.map { it.name })

                val postal = repository.searchPostal("891", 8)
                assertEquals(listOf("89101", "89102"), postal.map { it.postalCode })

                val fsa = repository.searchPostal("m5v", 8)
                assertEquals(listOf("M5V"), fsa.map { it.postalCode })
                assertEquals("Toronto (Entertainment District)", fsa.single().name)

                // Reloading under a new version replaces, not appends.
                repository.replaceDataset("fixture-v2", fixtureRows())
                assertEquals("fixture-v2", repository.loadedDatasetVersion())
                assertEquals(2, repository.searchPostal("891", 8).size)
            }
        }

        "packaged dataset loader loads the real resource and resolves Las Vegas" {
            runBlocking {
                val repository = JdbcTravelPlaceRepository(dataSource)
                TravelPlaceDatasetLoader(repository).loadIfStale()

                val version = repository.loadedDatasetVersion()
                assertTrue(!version.isNullOrBlank(), "Loader must record the dataset version")

                val vegas = repository.searchCities("las veg", 8)
                assertTrue(
                    vegas.any { it.name == "Las Vegas" && it.region == "Nevada" },
                    "Packaged dataset must resolve Las Vegas, Nevada; got ${vegas.map { it.name }}",
                )

                val zip = repository.searchPostal("89101", 8)
                assertEquals("Las Vegas", zip.single().name)

                // Second invocation with the same packaged version is a no-op (skip path).
                TravelPlaceDatasetLoader(repository).loadIfStale()
                assertEquals(version, repository.loadedDatasetVersion())
            }
        }

        "LIKE wildcards in a query match only themselves" {
            runBlocking {
                val repository = JdbcTravelPlaceRepository(dataSource)
                repository.replaceDataset("fixture-v1", fixtureRows())

                assertEquals(emptyList(), repository.searchCities("%", 8), "a bare % must not list the directory")
                assertEquals(emptyList(), repository.searchCities("_as", 8), "_ is not a one-character wildcard")
                assertEquals(emptyList(), repository.searchPostal("%", 8))
                assertEquals(emptyList(), repository.searchPostal("8910_", 8))
                assertEquals(listOf("Las Vegas"), repository.searchCities("las v", 8).map { it.name }, "ordinary prefixes still match")
                assertEquals("\\%a\\_b\\\\", likePrefixLiteral("%a_b\\"))
            }
        }

        "G3-F: a pin is labelled by the nearest city row, never a nearer postal centroid" {
            runBlocking {
                val repository = JdbcTravelPlaceRepository(dataSource)
                repository.replaceDataset("fixture-v1", fixtureRows())

                // Right on the M5V centroid: nearestPlace finds the postal row, nearestCity the city.
                assertEquals("postal", repository.nearestPlace(43.6444, -79.3937, 0.05)?.kind)
                assertEquals("Toronto", repository.nearestCity(43.6444, -79.3937, 0.1)?.name)
                assertEquals(null, repository.nearestCity(43.6444, -79.3937, 0.01))
            }
        }

        "the nearest country is resolved from coordinates, including near a border" {
            runBlocking {
                val repository = JdbcTravelPlaceRepository(dataSource)
                TravelPlaceDatasetLoader(repository).loadIfStale()

                assertEquals("US", repository.nearestCountryCode(36.17, -115.14)) // Las Vegas
                assertEquals("AE", repository.nearestCountryCode(25.2, 55.27)) // Dubai
                assertEquals("CA", repository.nearestCountryCode(43.65, -79.38)) // Toronto
                assertEquals("MX", repository.nearestCountryCode(32.53, -117.02)) // Tijuana, 20 km from San Diego
                // Mid-Pacific: nothing within range, so no country.
                assertEquals(null, repository.nearestCountryCode(0.0, -150.0))
            }
        }
    })
