package com.pynapli.server.presence

import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.grid.insertMatch
import com.pynapli.server.grid.setShowDistance
import com.pynapli.server.testsupport.PynapliTestDatabase
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.assertEquals

/**
 * SEC-5 (#36/#39): the production Grid presence scope. A viewer follows live only members within the
 * Grid's largest radius step of their own centre (a member hiding distance judged from their coarse
 * block), or members tied to them (here a match). A remembered id in another country reads offline.
 */
class GridPresenceWatchScopeIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource

        beforeTest {
            PynapliTestDatabase.reset()
        }

        "only members within reach or tied to the viewer are followable" {
            runBlocking {
                val viewer = UUID.randomUUID()
                val near = UUID.randomUUID()
                val nearHidden = UUID.randomUUID()
                val abroad = UUID.randomUUID()
                val abroadMatched = UUID.randomUUID()
                val noLocationStranger = UUID.randomUUID()
                dataSource.insertDiscoverableUser(viewer, "Viewer", age = 30, longitude = -122.08, latitude = 37.42)
                dataSource.insertDiscoverableUser(near, "Near", age = 30, longitude = -122.03, latitude = 37.45)
                dataSource.insertDiscoverableUser(nearHidden, "Hidden", age = 30, longitude = -122.10, latitude = 37.40)
                dataSource.setShowDistance(nearHidden, false)
                // Paris: ~9,000 km away.
                dataSource.insertDiscoverableUser(abroad, "Abroad", age = 30, longitude = 2.35, latitude = 48.85)
                dataSource.insertDiscoverableUser(abroadMatched, "Matched", age = 30, longitude = 2.36, latitude = 48.86)
                dataSource.insertMatch(viewer, abroadMatched)

                val scope = JdbcGridPresenceWatchScope(dataSource)
                val followable = scope.followableAmong(viewer, setOf(viewer, near, nearHidden, abroad, abroadMatched, noLocationStranger))

                assertEquals(setOf(near, nearHidden, abroadMatched), followable)
                assertEquals(emptySet(), scope.followableAmong(viewer, emptySet()))
            }
        }
    })
