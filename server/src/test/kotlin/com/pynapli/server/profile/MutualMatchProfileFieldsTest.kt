package com.pynapli.server.profile

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.UpdateDiscoverySettingsRequestDto
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * S2-4a: "Looking for" (profiles.looking_for) and "Who can like me" (discovery_settings.likes_from):
 * validated against the member kinds, canonical when stored, partial on update, and returned only on
 * the member's own profile.
 */
class MutualMatchProfileFieldsTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun lookingForAndLikesFromAreValidatedAgainstTheMemberKinds() {
        val bad = assertFailsWith<ProfileException> { UpdateProfileRequestDto(lookingFor = listOf("couple", "unicorn")).toProfileUpdate(Clock.systemUTC()) }
        assertEquals("INVALID_LOOKING_FOR", bad.code)
        val badLikes = assertFailsWith<ProfileException> { UpdateDiscoverySettingsRequestDto(likesFrom = listOf("woman")).toDiscoverySettingsUpdate() }
        assertEquals("INVALID_LIKES_FROM", badLikes.code)
        assertFailsWith<ProfileException> { UpdateDiscoverySettingsRequestDto(likesFrom = listOf("")).toDiscoverySettingsUpdate() }

        // Canonical: trimmed, lowercased, de-duplicated, sorted. Null = unchanged, empty = anyone.
        assertEquals(
            listOf("couple", "single_woman"),
            UpdateProfileRequestDto(lookingFor = listOf(" Single_Woman", "couple", "single_woman")).toProfileUpdate(Clock.systemUTC()).lookingFor,
        )
        assertNull(UpdateProfileRequestDto().toProfileUpdate(Clock.systemUTC()).lookingFor)
        assertEquals(emptyList(), UpdateDiscoverySettingsRequestDto(likesFrom = emptyList()).toDiscoverySettingsUpdate().likesFrom)
        assertNull(UpdateDiscoverySettingsRequestDto(allowFlirts = true).toDiscoverySettingsUpdate().likesFrom)
    }

    @Test
    fun lookingForAndLikesFromRoundTripAndArePartial() =
        runBlocking {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000004401")
            dataSource.insertUserWithProfile(userId, "Seb Dev")
            val repository = JdbcProfileRepository(dataSource)

            // Defaults: anyone, anyone.
            val before = requireNotNull(repository.getMe(userId))
            assertEquals(emptyList(), before.profile.lookingFor)
            assertEquals(emptyList(), before.discoverySettings.likesFrom)

            val withSettings =
                requireNotNull(
                    repository.updateDiscoverySettings(
                        userId,
                        UpdateDiscoverySettingsRequestDto(likesFrom = listOf("single_woman", "couple")).toDiscoverySettingsUpdate(),
                    ),
                )
            assertEquals(listOf("couple", "single_woman"), withSettings.discoverySettings.likesFrom)
            // Another setting leaves it alone.
            val other = requireNotNull(repository.updateDiscoverySettings(userId, UpdateDiscoverySettingsRequestDto(allowFlirts = false).toDiscoverySettingsUpdate()))
            assertEquals(listOf("couple", "single_woman"), other.discoverySettings.likesFrom)
            assertEquals(listOf("couple", "single_woman"), other.toDto().discoverySettings.likesFrom)

            val withLookingFor =
                requireNotNull(
                    repository.updateProfile(
                        userId,
                        UpdateProfileRequestDto(displayName = "Seb Dev", lookingFor = listOf("couple")).toProfileUpdate(Clock.systemUTC()),
                    ),
                )
            assertEquals(listOf("couple"), withLookingFor.profile.lookingFor)
            assertEquals(listOf("couple"), withLookingFor.toDto().profile.lookingFor)
            // An update that does not name it keeps it; an empty list clears it to anyone.
            val kept = requireNotNull(repository.updateProfile(userId, UpdateProfileRequestDto(displayName = "Seb Dev", bio = "Hi").toProfileUpdate(Clock.systemUTC())))
            assertEquals(listOf("couple"), kept.profile.lookingFor)
            val cleared = requireNotNull(repository.updateProfile(userId, UpdateProfileRequestDto(displayName = "Seb Dev", lookingFor = emptyList()).toProfileUpdate(Clock.systemUTC())))
            assertEquals(emptyList(), cleared.profile.lookingFor)
            requireNotNull(repository.updateDiscoverySettings(userId, UpdateDiscoverySettingsRequestDto(likesFrom = emptyList()).toDiscoverySettingsUpdate()))
            assertEquals(emptyList(), requireNotNull(repository.getMe(userId)).discoverySettings.likesFrom)
        }

    @Test
    fun theDatabaseRefusesAnUnknownKind() {
        val userId = UUID.fromString("00000000-0000-0000-0000-000000004402")
        dataSource.insertUserWithProfile(userId, "Seb Dev")
        assertFailsWith<java.sql.SQLException> {
            dataSource.connection.use { c ->
                c.prepareStatement("UPDATE profiles SET looking_for = ARRAY['unicorn']::text[] WHERE user_id = ?").use {
                    it.setObject(1, userId)
                    it.executeUpdate()
                }
            }
        }
        assertFailsWith<java.sql.SQLException> {
            dataSource.connection.use { c ->
                c.prepareStatement("UPDATE discovery_settings SET likes_from = ARRAY['single_man', 'x']::text[] WHERE user_id = ?").use {
                    it.setObject(1, userId)
                    it.executeUpdate()
                }
            }
        }
    }

    private fun DataSource.insertUserWithProfile(
        userId: UUID,
        displayName: String,
    ) {
        connection.use { connection ->
            listOf(
                "INSERT INTO users (id, status) VALUES (?, 'active')",
                "INSERT INTO profiles (user_id, display_name, moderation_status, visibility_status) VALUES (?, '$displayName', 'approved', 'visible')",
                "INSERT INTO discovery_settings (user_id, grid_visible, swipe_visible, show_distance) VALUES (?, true, true, true)",
            ).forEach { sql ->
                connection.prepareStatement(sql).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeUpdate()
                }
            }
        }
    }
}
