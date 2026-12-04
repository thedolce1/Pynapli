package com.pynapli.server.admin

import com.pynapli.server.moderation.ModerationException
import com.pynapli.server.profile.AdminGenderSetOutcome
import com.pynapli.server.profile.AdminGenderSetResult
import com.pynapli.server.profile.DiscoverySettingsRecord
import com.pynapli.server.profile.DiscoverySettingsUpdate
import com.pynapli.server.profile.GenderChangeRecord
import com.pynapli.server.profile.MeRecord
import com.pynapli.server.profile.ProfileRecord
import com.pynapli.server.profile.ProfileRepository
import com.pynapli.server.profile.ProfileUpdate
import com.pynapli.server.profile.PublicProfileRecord
import com.pynapli.shared.network.dto.ProfileLinkDto
import com.pynapli.shared.network.dto.ProfileLinksSummaryDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdminUserLookupServiceTest {
    private val userId = UUID.randomUUID()
    private val partnerId = UUID.randomUUID()

    @Test
    fun composesTheConsolidatedViewAndAuditsTheLookup() =
        runBlocking {
            val repository = RecordingLookupRepository()
            val service =
                AdminUserLookupService(
                    profileRepository = FakeProfileRepository(present = true),
                    repository = repository,
                    entitlementLookup = { entitlement(tier = "social", source = "play_store") },
                    partnerLinkLookup = { linkedSummary() },
                )

            val view = service.lookup(actorId = "ops-1", userId = userId, reason = "report follow-up")

            assertEquals(userId.toString(), view.userId)
            assertEquals("active", view.accountStatus)
            assertEquals("Alex", view.displayName)
            assertEquals("social", view.subscriptionTier)
            assertEquals(true, view.partnerLinked)
            assertEquals(partnerId.toString(), view.linkedPartnerUserId)
            assertEquals("watch", view.riskTier)
            assertEquals(1, view.recentRiskReasons.size)
            assertEquals(2, view.reportsAgainstCount)

            // The lookup was audited with the actor + reason (a real data reveal).
            assertEquals(Triple("ops-1", userId, "report follow-up"), repository.audited)
        }

    @Test
    fun theLookupShowsTheGenderHistoryAndSupportCanChangeItPastTheLock() =
        runBlocking {
            val repository = RecordingLookupRepository()
            val profiles = FakeProfileRepository(present = true)
            val service =
                AdminUserLookupService(
                    profileRepository = profiles,
                    repository = repository,
                    entitlementLookup = { entitlement(tier = "free", source = "none") },
                    partnerLinkLookup = { ProfileLinksSummaryDto() },
                )

            val view = service.lookup(actorId = "ops-1", userId = userId, reason = "gender ticket")
            assertEquals("man", view.gender)
            assertEquals(false, view.genderChangeAvailable)
            assertEquals(listOf("onboarding", "editor"), view.genderChanges.map { it.source })

            val changed = service.setGender(actorId = "ops-1", userId = userId, gender = " Trans_Woman ", reason = "ticket 42")
            assertEquals("trans_woman", changed.gender)
            assertEquals("support", changed.genderChanges.last().source)
            assertEquals("ops-1", changed.genderChanges.last().changedBy)
            assertTrue(changed.changed)
            assertEquals(listOf("ops-1", userId, "ticket 42", "man", "trans_woman"), profiles.genderAudit)

            // The same gender again is not a change: answered as unchanged, nothing recorded.
            val again = service.setGender(actorId = "ops-1", userId = userId, gender = "trans_woman", reason = "ticket 43")
            assertEquals(false, again.changed)
            assertEquals(3, again.genderChanges.size)

            assertEquals(
                "INVALID_GENDER",
                assertFailsWith<ModerationException> {
                    service.setGender(actorId = "ops-1", userId = userId, gender = "self_describe", reason = "x")
                }.code,
            )
        }

    @Test
    fun unknownUserIsNotFoundAndIsNotAudited() =
        runBlocking {
            val repository = RecordingLookupRepository()
            val service =
                AdminUserLookupService(
                    profileRepository = FakeProfileRepository(present = false),
                    repository = repository,
                    entitlementLookup = { entitlement(tier = "free", source = "none") },
                    partnerLinkLookup = { ProfileLinksSummaryDto() },
                )

            val error =
                assertFailsWith<ModerationException> {
                    service.lookup(actorId = "ops-1", userId = userId, reason = "x")
                }
            assertEquals("USER_NOT_FOUND", error.code)
            assertTrue(repository.audited == null)
        }

    private fun entitlement(
        tier: String,
        source: String,
    ) = SubscriptionEntitlementDto(
        tier = tier,
        source = source,
        displayName = tier.replaceFirstChar { it.uppercase() },
        linkedPartnerIncluded = tier != "free",
    )

    private fun linkedSummary() =
        ProfileLinksSummaryDto(
            current =
                ProfileLinkDto(
                    linkId = UUID.randomUUID().toString(),
                    otherUserId = partnerId.toString(),
                    status = "active",
                    direction = "outgoing",
                    createdAt = "2026-06-01T00:00:00Z",
                ),
        )

    private inner class RecordingLookupRepository : AdminUserLookupRepository {
        var audited: Triple<String, UUID, String>? = null

        override suspend fun moderationFacts(userId: UUID): AdminUserModerationFacts =
            AdminUserModerationFacts(
                riskTier = "watch",
                riskScore = 35,
                lastReviewedAt = null,
                recentRiskReasons =
                    listOf(
                        AdminUserRiskReason("report", "harassment_report", 35, Instant.parse("2026-06-10T00:00:00Z")),
                    ),
                reportsAgainstCount = 2,
                reportsByCount = 0,
                blocksAgainstCount = 1,
                blocksByCount = 0,
                activeSessionCount = 1,
                activeDeviceCount = 1,
                recentModerationActions = emptyList(),
            )

        override suspend fun recordLookupAudit(
            actorId: String,
            userId: UUID,
            reason: String,
        ) {
            audited = Triple(actorId, userId, reason)
        }
    }

    private inner class FakeProfileRepository(
        private val present: Boolean,
    ) : ProfileRepository {
        var gender: String = "man"
        val changes =
            mutableListOf(
                GenderChangeRecord(null, "man", "onboarding", null, Instant.parse("2026-12-01T00:00:00Z")),
                GenderChangeRecord("woman", "man", "editor", null, Instant.parse("2026-12-02T00:00:00Z")),
            )

        // The (actor, user, reason, from, to) the repository was asked to audit in its transaction.
        var genderAudit: List<Any?>? = null

        override suspend fun adminSetGender(
            userId: UUID,
            gender: String,
            adminActorId: String,
            reason: String,
        ): AdminGenderSetResult? {
            if (!present) return null
            if (gender == this.gender) return AdminGenderSetResult(AdminGenderSetOutcome.Unchanged, requireNotNull(getMe(userId)))
            changes += GenderChangeRecord(this.gender, gender, "support", adminActorId, Instant.parse("2026-12-03T00:00:00Z"))
            genderAudit = listOf(adminActorId, userId, reason, this.gender, gender)
            this.gender = gender
            return AdminGenderSetResult(AdminGenderSetOutcome.Changed, requireNotNull(getMe(userId)))
        }

        override suspend fun genderChanges(userId: UUID): List<GenderChangeRecord> = changes.toList()

        override suspend fun getMe(userId: UUID): MeRecord? =
            if (!present) {
                null
            } else {
                MeRecord(
                    userId = userId,
                    userStatus = "active",
                    profile =
                        ProfileRecord(
                            userId = userId,
                            displayName = "Alex",
                            birthdate = null,
                            displayAge = 31,
                            gender = gender,
                            genderChangeAvailable = false,
                            orientation = "bisexual",
                            relationshipContext = "single",
                            discoveryStyle = "social",
                            profileCompletenessScore = 80,
                            moderationStatus = "approved",
                            visibilityStatus = "visible",
                            ageVerified = true,
                        ),
                    discoverySettings =
                        DiscoverySettingsRecord(
                            gridVisible = true,
                            swipeVisible = true,
                            eventsVisible = true,
                            showDistance = true,
                            showInViewedLists = true,
                            incognito = false,
                            allowGridMessages = true,
                            gridMessagePolicy = "everyone",
                            allowFlirts = true,
                            allowIntroNotes = true,
                            allowAlbumRequests = true,
                            soloEnabled = true,
                            togetherEnabled = false,
                            socialEnabled = true,
                            visibleWhileTraveling = true,
                            sharePsyncSoloMatches = false,
                        ),
                )
            }

        override suspend fun getPublicProfile(
            viewerUserId: UUID,
            targetUserId: UUID,
        ): PublicProfileRecord? = null

        override suspend fun updateProfile(
            userId: UUID,
            update: ProfileUpdate,
        ): MeRecord? = null

        override suspend fun updateDiscoverySettings(
            userId: UUID,
            update: DiscoverySettingsUpdate,
        ): MeRecord? = null
    }
}
