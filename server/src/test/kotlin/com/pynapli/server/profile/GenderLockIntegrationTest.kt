package com.pynapli.server.profile

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.verification.insertVerificationUser
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S2-4c gender lock against Postgres: a first set is free, one editor change is allowed, the next is
 * GENDER_CHANGE_LOCKED with nothing written, the same gender is not a change, two concurrent changes
 * cannot both use the one change, and support can change it after the lock.
 */
class GenderLockIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val clock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    private fun service() = ProfileService(JdbcProfileRepository(dataSource), clock)

    @Test
    fun firstSetIsFreeOneEditorChangeThenLocked() =
        runBlocking {
            val userId = dataSource.insertVerificationUser("Alex")
            val repository = JdbcProfileRepository(dataSource)
            val service = service()

            val first = service.updateProfile(userId, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))
            assertEquals("man", first.profile.gender)
            assertTrue(first.profile.genderChangeAvailable, "a first set does not use the change")

            // The same gender again (and an unrelated save) is not a change.
            service.updateProfile(userId, UpdateProfileRequestDto(gender = "man", bio = "Hi"))
            service.updateProfile(userId, UpdateProfileRequestDto(bio = "Hello"))
            assertEquals(1, repository.genderChanges(userId).size)

            val changed = service.updateProfile(userId, UpdateProfileRequestDto(gender = "woman"))
            assertEquals("woman", changed.profile.gender)
            assertFalse(changed.profile.genderChangeAvailable, "the one change is used")

            val error =
                assertFailsWith<ProfileException> {
                    service.updateProfile(userId, UpdateProfileRequestDto(gender = "non_binary", bio = "Changed"))
                }
            assertEquals("GENDER_CHANGE_LOCKED", error.code)
            val after = requireNotNull(repository.getMe(userId)).profile
            assertEquals("woman", after.gender)
            assertEquals("Hello", after.bio, "a refused change writes nothing")

            // Saving the locked gender again still works.
            assertEquals("woman", service.updateProfile(userId, UpdateProfileRequestDto(gender = "woman")).profile.gender)

            val history = repository.genderChanges(userId)
            assertEquals(listOf("onboarding", "editor"), history.map { it.source })
            assertNull(history[0].fromGender)
            assertEquals("man", history[1].fromGender)
            assertEquals("woman", history[1].toGender)
        }

    @Test
    fun aFirstSetOutsideOnboardingIsRecordedAsTheGate() =
        runBlocking {
            val viaGate = dataSource.insertVerificationUser("Sam")
            val noHint = dataSource.insertVerificationUser("Kim")
            service().updateProfile(viaGate, UpdateProfileRequestDto(gender = "non_binary", genderSource = "gate"))
            // An older client sends no source: a first set is never an editor change.
            service().updateProfile(noHint, UpdateProfileRequestDto(gender = "woman"))

            val repository = JdbcProfileRepository(dataSource)
            assertEquals(listOf("gate"), repository.genderChanges(viaGate).map { it.source })
            assertEquals(listOf("gate"), repository.genderChanges(noHint).map { it.source })
            assertTrue(requireNotNull(repository.getMe(noHint)).profile.genderChangeAvailable)
        }

    @Test
    fun twoConcurrentChangesCannotBothUseTheOneChange() =
        runBlocking {
            val userId = dataSource.insertVerificationUser("Race")
            service().updateProfile(userId, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))

            val outcomes =
                listOf("woman", "non_binary", "trans_woman", "trans_man")
                    .map { gender ->
                        async(Dispatchers.IO) {
                            runCatching { service().updateProfile(userId, UpdateProfileRequestDto(gender = gender)) }
                        }
                    }.awaitAll()

            assertEquals(1, outcomes.count { it.isSuccess }, "exactly one change wins")
            assertTrue(
                outcomes.filter { it.isFailure }.all { (it.exceptionOrNull() as? ProfileException)?.code == "GENDER_CHANGE_LOCKED" },
            )
            val editorRows = JdbcProfileRepository(dataSource).genderChanges(userId).count { it.source == "editor" }
            assertEquals(1, editorRows)
        }

    @Test
    fun supportCanChangeItAfterTheLockAndIsRecorded() =
        runBlocking {
            val userId = dataSource.insertVerificationUser("Locked")
            val repository = JdbcProfileRepository(dataSource)
            service().updateProfile(userId, UpdateProfileRequestDto(gender = "man", genderSource = "onboarding"))
            service().updateProfile(userId, UpdateProfileRequestDto(gender = "woman"))

            val updated = requireNotNull(repository.adminSetGender(userId, "trans_woman", adminActorId = "ops-1"))

            assertEquals("trans_woman", updated.profile.gender)
            val support = repository.genderChanges(userId).last()
            assertEquals("support", support.source)
            assertEquals("ops-1", support.changedBy)
            assertEquals("woman", support.fromGender)
            // Support does not hand the member a new in-app change.
            assertFalse(updated.profile.genderChangeAvailable)
            assertNull(repository.adminSetGender(UUID.randomUUID(), "man", adminActorId = "ops-1"))
        }
}
