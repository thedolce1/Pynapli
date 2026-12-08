package com.pynapli.server.activity

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.testsupport.PynapliTestDatabase
import io.kotest.core.spec.style.StringSpec
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * RT-1 (red team R11): a flirt and a private album request honour the target's "Who can like me" exactly as
 * a like does, with each endpoint's existing neutral refusal (no new code to tell it apart from a block).
 */
class WhoCanLikeMeSignalsIntegrationTest :
    StringSpec({
        val dataSource = PynapliTestDatabase.dataSource
        val sender = UUID.fromString("00000000-0000-0000-0000-000000000f21")
        val target = UUID.fromString("00000000-0000-0000-0000-000000000f22")

        beforeTest {
            PynapliTestDatabase.reset()
            dataSource.insertDiscoverableUser(sender, "Sender", 35, -79.38, 43.65)
            dataSource.insertDiscoverableUser(target, "Target", 33, -79.381, 43.651)
        }

        fun activity(): ActivityService =
            ActivityService(
                repository = JdbcActivityRepository(dataSource, contactBlockTokens = ContactBlockTokens.localDevelopment()),
            )

        fun likesFrom(vararg kinds: String) {
            dataSource.connection.use { connection ->
                connection.prepareStatement("UPDATE discovery_settings SET likes_from = ? WHERE user_id = ?").use { statement ->
                    statement.setArray(1, connection.createArrayOf("text", kinds.toList().toTypedArray()))
                    statement.setObject(2, target)
                    statement.executeUpdate()
                }
            }
        }

        "a couples-only target refuses a single's flirt and album request with the usual neutral refusals" {
            runBlocking {
                likesFrom("couple")

                assertEquals("FLIRT_NOT_ALLOWED", assertFailsWith<ActivityException> { activity().sendFlirt(sender, target) }.code)
                assertEquals(
                    "ALBUM_REQUEST_NOT_ALLOWED",
                    assertFailsWith<ActivityException> { activity().requestAlbumAccess(sender, target) }.code,
                )
            }
        }

        "a target who takes likes from everyone gets the flirt" {
            runBlocking {
                likesFrom()

                assertTrue(activity().sendFlirt(sender, target).sent)
            }
        }
    })
