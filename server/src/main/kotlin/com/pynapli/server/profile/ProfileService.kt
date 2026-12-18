package com.pynapli.server.profile

import com.pynapli.server.activity.ActivityService
import com.pynapli.server.favorites.FavoriteService
import com.pynapli.server.media.MediaAssetUrlResolver
import com.pynapli.server.media.forAssetsOrOriginals
import com.pynapli.server.presence.LastActiveRepository
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.profiling.profile
import com.pynapli.server.safety.BlockRepository
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.server.safety.RiskPolicyService
import com.pynapli.shared.network.dto.MeDto
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.network.dto.UpdateDiscoverySettingsRequestDto
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import com.pynapli.shared.presence.LastActiveBucket
import kotlinx.coroutines.CoroutineScope
import java.time.Clock
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

class ProfileService(
    private val repository: ProfileRepository,
    private val clock: Clock = Clock.systemUTC(),
    private val mediaAssetUrlResolver: MediaAssetUrlResolver? = null,
    activityService: ActivityService? = null,
    private val blockRepository: BlockRepository? = null,
    private val riskPolicyService: RiskPolicyService? = null,
    private val presenceService: PresenceService? = null,
    private val rateLimitService: RateLimitService? = null,
    private val bioScanner: ProfileBioScanner = AcceptAllProfileBioScanner,
    profileViewRecordScope: CoroutineScope? = null,
    profileViewRecordConcurrency: Int = 4,
    private val lastActiveRepository: LastActiveRepository? = null,
    private val favoriteService: FavoriteService? = null,
    // "Hide from people you know": someone hiding from the viewer is PROFILE_NOT_FOUND (as a deleted
    // or hidden profile is), and never shows as the partner on someone else's profile.
    private val contactBlockVisibility: com.pynapli.server.contactblocks.ContactBlockVisibility? = null,
    // G2-2: stable cache keys on every photo, the partner mini as a thumbnail, and the first
    // photo's thumbnail key so the pager paints the cached Grid tile first.
    private val mediaImages: com.pynapli.server.media.MediaImageResolver? = null,
    // The viewer's own hides: a partner the viewer hid is stripped from the profile's partner preview,
    // exactly as the Grid and Favorites strip it from the tile (G2-4 partner strip parity).
    private val hiddenProfileRepository: com.pynapli.server.safety.HiddenProfileRepository? = null,
    // Viewed Me from Swipe (S2-1): an open from Swipe leaves no view, for someone recently dealt.
    private val recentlyDealtLookup: com.pynapli.server.swipe.RecentlyDealtLookup? = null,
    // Unmatch (S2-1): an unmatched pair still see each other on the Grid, but can't message.
    private val unmatchLookup: com.pynapli.server.swipe.UnmatchLookup? = null,
    // S2-7 review: turning a surface's visibility off while online sends that surface's watchers an
    // ordinary "went offline", so no dot stays stuck on "online" (null: no hook, as before).
    private val presenceEligibilityLoss: com.pynapli.server.presence.PresenceEligibilityLossNotifier? = null,
    // P-3b R6: "Like back" on the profile when the viewer's Likes You reveals a live like from this person
    // (null: never offered).
    private val likeBackOffer: com.pynapli.server.swipe.LikeBackOfferLookup? = null,
    // AC-8 review: the profile's online dot goes through the Grid's presence gate (core.presenceVisibility), as
    // Activity rows (ActivityFeedActions.onlineActorIdsFor) and Swipe cards do. Null: nobody shows online.
    private val presenceVisibility: com.pynapli.server.presence.PresenceVisibility? = null,
    // SEC-5 review #1: the online dot and last-active line only for someone the viewer may follow (their reach,
    // a visible tie, a favorite: JdbcGridPresenceWatchScope); anyone else's presence is unknown, so polling a
    // remembered id from another city tells nothing. Null: no scope (unit tests); production supplies it.
    // The fetch itself is budgeted per viewer by the PROFILE_FETCH route rule (300 an hour).
    private val presenceFollowScope: com.pynapli.server.presence.GridPresenceWatchScope? = null,
) {
    private val profileViewRecorder =
        ProfileViewActivityRecorder(
            activityService = activityService,
            scope = profileViewRecordScope,
            concurrency = profileViewRecordConcurrency,
        )

    suspend fun getMe(userId: UUID): MeDto = repository.getMe(userId)?.toDto() ?: throw ProfileException("PROFILE_NOT_FOUND")

    suspend fun getPublicProfile(
        viewerUserId: UUID,
        targetUserId: UUID,
        // The client opened it from Swipe or the Psync deck (`?source=swipe`). Only ever removes a view, and
        // only for someone the server dealt to the viewer recently, solo or on their Psync deck (RecentlyDealtLookup).
        fromSwipe: Boolean = false,
    ): PublicProfileDto {
        val profile = visiblePublicProfile(viewerUserId, targetUserId)
        // Viewed Me (founder decision 2026-12-01): Grid, Activity and chat opens count; an open from
        // Swipe does not, but only when the server confirms the person was dealt to the viewer
        // (otherwise the claim is ignored and the view is recorded as before).
        val skipView =
            fromSwipe &&
                profile("profile.swipeSource") {
                    runCatching { recentlyDealtLookup?.wasRecentlyDealt(viewerUserId, targetUserId) }.getOrNull() == true
                }
        if (!skipView) {
            profile("profile.activityRecord") {
                profileViewRecorder.record(viewerUserId, targetUserId)
            }
        }
        return withViewerSignals(viewerUserId, targetUserId, profile)
    }

    /**
     * MC-2 (M14): the target's linked partner exactly as [getPublicProfile] would show it to [viewerUserId] (the
     * same [visiblePublicProfile] call fills `linkedPartner`), or null when the profile or its partner is hidden
     * from the viewer. No side effects: no Viewed Me, no presence. Used by "Also block {partner}".
     */
    suspend fun visibleLinkedPartnerUserId(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): UUID? {
        val profile =
            try {
                visiblePublicProfile(viewerUserId, targetUserId)
            } catch (_: ProfileException) {
                return null
            }
        return profile.linkedPartner?.userId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    }

    /**
     * Every visibility gate of the public profile and its partner mini (blocks, risk, "hide from people you know",
     * the viewer's own hides, the partner-visibility SQL): PROFILE_NOT_FOUND, or the profile as this viewer may see it.
     */
    private suspend fun visiblePublicProfile(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): PublicProfileDto {
        if (profile("profile.blockCheck") { blockRepository?.isBlockedEitherWay(viewerUserId, targetUserId) } == true) {
            throw ProfileException("PROFILE_NOT_FOUND")
        }
        if (profile("profile.riskCheck") { riskPolicyService?.shouldHideFromDiscovery(targetUserId) } == true) {
            throw ProfileException("PROFILE_NOT_FOUND")
        }
        val hiddenFromViewer = profile("profile.contactBlocks") { contactBlockVisibility?.hiddenFrom(viewerUserId).orEmpty() }
        if (targetUserId in hiddenFromViewer) throw ProfileException("PROFILE_NOT_FOUND")
        val fetched =
            profile("profile.repository") {
                repository.getPublicProfile(viewerUserId, targetUserId)?.let { record ->
                    val images =
                        mediaImages.forAssetsOrOriginals(
                            mediaAssetUrlResolver,
                            // Every pager photo (S2-5b card renditions) plus the partner mini: one lookup.
                            listOf(record.profilePhotoMediaAssetId, record.linkedPartnerThumbnailMediaAssetId) + record.profilePhotoMediaAssetIds,
                        )
                    record.toDto(mediaAssetUrlResolver, images)
                }
            }
                ?: throw ProfileException("PROFILE_NOT_FOUND")
        val partnerId = fetched.linkedPartner?.userId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        // Strip the partner hiding from the viewer, and the partner the viewer hid (Grid and Favorites
        // parity). The hide list is only read when there is a partner to test.
        val partnerStripped =
            partnerId != null &&
                (
                    partnerId in hiddenFromViewer ||
                        profile("profile.viewerHides") {
                            hiddenProfileRepository?.listHiddenProfileIds(viewerUserId).orEmpty()
                        }.contains(partnerId)
                )
        return if (partnerStripped) {
            // Every couple signal goes with the partner: the couple badges would name the hidden link.
            fetched.copy(linkedPartner = null, coupleVerified = false, metInPersonAsCouple = false)
        } else {
            fetched
        }
    }

    // The per-viewer signals on an already visible profile: unmatch, presence, favorite, Like back.
    private suspend fun withViewerSignals(
        viewerUserId: UUID,
        targetUserId: UUID,
        profile: PublicProfileDto,
    ): PublicProfileDto {
        val unmatched =
            profile("profile.unmatch") {
                runCatching { unmatchLookup?.isUnmatched(viewerUserId, targetUserId) }.getOrNull() == true
            }
        // Always read first, whatever it answers, so its cost never says anything about the presence below.
        val followable = profile("profile.presenceScope") { mayFollow(viewerUserId, targetUserId) }
        val online = followable && profile("profile.presence") { isOnline(targetUserId) }
        // Not followable: no label at all (a bucket for online=false would still describe the real last activity).
        val lastActive = if (followable) profile("profile.lastActive") { lastActiveBucket(targetUserId, online) } else null
        val favorite =
            profile("profile.favorite") {
                runCatching { favoriteService?.isFavorite(viewerUserId, targetUserId) }.getOrNull() ?: false
            }
        // P-3b R6. Deliberately NOT a named profiling span (and run whatever `unmatched` says): its cost must
        // never be separately measurable, or it would tell a capped viewer whether a hidden liker exists.
        val likeBackOffered = runCatching { likeBackOffer?.likeBackOffered(viewerUserId, targetUserId) }.getOrNull() == true
        val likeBackAvailable = !unmatched && likeBackOffered
        return profile.copy(
            online = online,
            lastActive = lastActive,
            favorite = favorite,
            likeBackAvailable = likeBackAvailable,
            // The messaging guard refuses an unmatched pair; the Message button agrees.
            allowGridMessages = profile.allowGridMessages && !unmatched,
            messagingUnavailableReason = if (unmatched) null else profile.messagingUnavailableReason,
        )
    }

    /**
     * Coarse last seen (GRID_IMPLEMENTATION_SPEC "Presence States"): only the bucket key leaves the
     * server, never the timestamp, and nothing at all for someone browsing incognito. Fails safe to
     * no label.
     */
    private suspend fun lastActiveBucket(
        targetUserId: UUID,
        online: Boolean,
    ): String? {
        val repository = lastActiveRepository ?: return null
        val lookup = runCatching { repository.lookup(targetUserId) }.getOrNull() ?: return null
        if (lookup.hidden) return null
        val since =
            lookup.lastActiveAt?.let { at ->
                java.time.Duration
                    .between(at, clock.instant())
                    .toMillis()
                    .milliseconds
            }
        return LastActiveBucket.bucketFor(online = online, sinceLastActive = since)?.key
    }

    // SEC-5 review #1: inside the viewer's presence follow scope. Fails closed (an error: unknown).
    private suspend fun mayFollow(
        viewerUserId: UUID,
        targetUserId: UUID,
    ): Boolean {
        val scope = presenceFollowScope ?: return true
        return try {
            targetUserId in scope.followableAmong(viewerUserId, setOf(targetUserId))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    // Fail-safe presence lookup: online in Redis now AND past the Grid's presence gate (active, profile visible,
    // Grid-visible, not incognito, not hidden while travelling, not quarantined), so the sheet never shows a dot the
    // Grid or an Activity row would hide. Fails closed: no presence service or gate, or any presence/Redis/database
    // error, reads "offline" rather than failing the profile fetch.
    private suspend fun isOnline(targetUserId: UUID): Boolean {
        val service = presenceService ?: return false
        val gate = presenceVisibility ?: return false
        return try {
            targetUserId in service.onlineUserIds(listOf(targetUserId)) && gate.broadcastable(targetUserId)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    suspend fun updateProfile(
        userId: UUID,
        request: UpdateProfileRequestDto,
    ): MeDto {
        requireProfileMutationRateLimit(userId)
        val current = repository.getMe(userId) ?: throw ProfileException("PROFILE_NOT_FOUND")
        val update =
            request
                .keepingUnsent(current.profile)
                .toProfileUpdate(
                    clock,
                    storedDisplayName = current.profile.displayName,
                    storedBio = current.profile.bio,
                ).copy(
                    // S2-4c: the repository decides the gender lock in its transaction, on what it reads there.
                    genderProvided = request.gender != null,
                    genderSourceHint = request.genderSource,
                )

        // PROFILE_SETTINGS_SPEC: high-sensitivity lifestyle terms are age-gated,
        // mirroring the filter-side gate in SavedGridFilterService/deck requests.
        // Experience level is a lifestyle term too; boundaries are consent wording (low
        // sensitivity per LANGUAGE_AND_TAXONOMY_SPEC) and are not gated.
        if (!update.lifestyleTags.isNullOrEmpty() || update.experienceLevel != null) {
            if (!current.profile.ageVerified) throw ProfileException("AGE_VERIFICATION_REQUIRED")
        }

        if (update.bioProvided && update.bio != null && bioScanner.scan(update.bio) == ProfileBioScanner.Decision.Reject) {
            throw ProfileException("BIO_REJECTED")
        }

        return repository.updateProfile(userId, update)?.toDto() ?: throw ProfileException("PROFILE_NOT_FOUND")
    }

    suspend fun updateDiscoverySettings(
        userId: UUID,
        request: UpdateDiscoverySettingsRequestDto,
    ): MeDto {
        requireProfileMutationRateLimit(userId)
        val update = request.toDiscoverySettingsUpdate()
        // Only the settings that decide presence eligibility read it, before and after the write.
        val affectsPresence = update.gridVisible != null || update.swipeVisible != null || update.visibleWhileTraveling != null
        val surfacesBefore = if (affectsPresence) presenceEligibilityLoss?.surfacesBefore(userId) else null
        val me = repository.updateDiscoverySettings(userId, update)?.toDto() ?: throw ProfileException("PROFILE_NOT_FOUND")
        surfacesBefore?.let { presenceEligibilityLoss?.afterChange(userId, it) }
        return me
    }

    // D2 hardening: profile/settings writes run validation + the bio scanner, so cap their velocity.
    // updateProfile and updateDiscoverySettings share one PROFILE_UPDATE budget.
    private suspend fun requireProfileMutationRateLimit(userId: UUID) {
        if (rateLimitService?.check(userId, RateLimitedAction.PROFILE_UPDATE)?.allowed == false) {
            throw ProfileException("RATE_LIMITED")
        }
    }
}

class ProfileException(
    val code: String,
) : RuntimeException(code)
