package com.pynapli.server.verification

import com.pynapli.server.account.JdbcAccountLifecycleRepository
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.grid.hydrateGridCards
import com.pynapli.server.media.JdbcMediaRepository
import com.pynapli.server.media.LocalMediaAssetUrlResolver
import com.pynapli.server.media.MediaVerificationSelfieGateway
import com.pynapli.server.media.StaticMediaUploadSigner
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.profile.JdbcProfileRepository
import com.pynapli.server.profilelink.JdbcProfileLinkRepository
import com.pynapli.server.swipe.SwipeCardRecord
import com.pynapli.server.swipe.SwipeDtoMapper
import com.pynapli.server.swipe.hydrateDeckCards
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.CreatePhotoVerificationUploadRequestDto
import com.pynapli.shared.network.dto.PhotoVerificationStatus
import com.pynapli.shared.network.dto.SubmitPhotoVerificationRequestDto
import kotlinx.coroutines.runBlocking
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RT-5 D1 (TRUST_AND_SAFETY_SPEC "Couple verification"): the couple badge is the link's approved joint
 * couple selfie (exactly two faces), taken by either partner, cleared when the link ends or when either
 * partner's main photo changes (which also clears that person's own badge), and never carried into a
 * relink. Verification runs through the real review flow; photo changes are raw writes, judged by the
 * V173 deferred triggers at commit.
 */
class CoupleVerificationIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val clock = MutableClock(Instant.now().truncatedTo(ChronoUnit.SECONDS))
    private var faces: Int? = 2

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        faces = 2
    }

    @Test
    fun aCoupleSelfieWithOneFaceIsRejected() =
        runBlocking {
            val (_, owner, partner) = linkedCouple()
            faces = 1
            val status = service().submitCouple(owner)
            assertEquals(PhotoVerificationStatus.REJECTED, status)
            assertFalse(dataSource.linkIsCoupleVerified(owner, partner))
            // Both partners see the outcome.
            assertEquals(PhotoVerificationStatus.REJECTED, service().status(partner, PhotoVerificationKind.COUPLE).status)
        }

    @Test
    fun approvalVerifiesTheCoupleOnBothHubsAndTouchesNoProfile() =
        runBlocking {
            val (viewer, owner, partner) = linkedCouple()
            val service = service()

            assertEquals(PhotoVerificationStatus.PENDING, service.submitCouple(partner))
            // Either partner's selfie covers the pair: the other sees it under review and cannot start one.
            assertEquals(PhotoVerificationStatus.PENDING, service.status(owner, PhotoVerificationKind.COUPLE).status)
            assertFailsWith<VerificationException> { service.requestChallenge(owner, PhotoVerificationKind.COUPLE) }

            service.approve(dataSource.latestCoupleAttemptId(partner).toString(), "senior-1", null)

            assertTrue(gridCoupleVerified(viewer, owner))
            assertTrue(gridCoupleVerified(viewer, partner))
            assertTrue(swipeCoupleVerified(viewer, owner))
            assertEquals(true, assertNotNull(JdbcProfileRepository(dataSource).getPublicProfile(viewer, owner)).coupleVerified)
            for (member in listOf(owner, partner)) {
                assertEquals(PhotoVerificationStatus.VERIFIED, service.status(member, PhotoVerificationKind.COUPLE).status)
                // A couple selfie is not an individual verification.
                assertNull(dataSource.profileVerifiedAt(member))
                assertEquals(PhotoVerificationStatus.NONE, service.status(member).status)
            }
        }

    @Test
    fun unlinkClearsTheCoupleBadgeAndARelinkStartsUnverified() =
        runBlocking {
            val (viewer, owner, partner) = linkedCouple()
            val service = service()
            service.verifyCouple(owner)
            assertTrue(gridCoupleVerified(viewer, owner))

            val links = JdbcProfileLinkRepository(dataSource)
            assertTrue(links.unlinkCurrent(owner))
            assertFalse(dataSource.linkIsCoupleVerified(owner, partner))
            assertEquals(PhotoVerificationStatus.NONE, service.status(owner, PhotoVerificationKind.COUPLE).status)

            // The same pair relinks through acceptInvitation, which reuses both rows.
            val invite = links.createInvitation(partner, owner) { UUID.randomUUID() }
            links.acceptInvitation(owner, invite.linkId) { UUID.randomUUID() }
            assertFalse(dataSource.linkIsCoupleVerified(owner, partner))
            assertFalse(gridCoupleVerified(viewer, owner))
            // The old approved attempt reads as nothing to do: a new joint selfie is needed.
            assertEquals(PhotoVerificationStatus.NONE, service.status(partner, PhotoVerificationKind.COUPLE).status)
            assertEquals(
                PhotoVerificationStatus.CHALLENGE,
                service.requestChallenge(partner, PhotoVerificationKind.COUPLE).status,
            )
        }

    @Test
    fun aSubmittedSelfieCoversThePairEvenWhenThePartnerHoldsALaterPose() =
        runBlocking {
            val (_, owner, partner) = linkedCouple()
            val service = service()
            val ownerChallenge = assertNotNull(service.requestChallenge(owner, PhotoVerificationKind.COUPLE).challenge).challengeId
            clock.advance(java.time.Duration.ofSeconds(5))
            val partnerChallenge = assertNotNull(service.requestChallenge(partner, PhotoVerificationKind.COUPLE).challenge).challengeId
            clock.advance(java.time.Duration.ofSeconds(5))
            val slot =
                service.createSelfieUpload(
                    owner,
                    CreatePhotoVerificationUploadRequestDto(challengeId = ownerChallenge, contentType = "image/jpeg", byteSize = 40_000),
                    PhotoVerificationKind.COUPLE,
                )
            service.submit(owner, SubmitPhotoVerificationRequestDto(ownerChallenge, slot.mediaAssetId), PhotoVerificationKind.COUPLE)

            assertEquals(PhotoVerificationStatus.PENDING, service.status(owner, PhotoVerificationKind.COUPLE).status)
            assertEquals(PhotoVerificationStatus.PENDING, service.status(partner, PhotoVerificationKind.COUPLE).status)
            // The partner's own pose can no longer be used: one selfie per pair waits for review.
            val partnerSlot =
                service.createSelfieUpload(
                    partner,
                    CreatePhotoVerificationUploadRequestDto(challengeId = partnerChallenge, contentType = "image/jpeg", byteSize = 40_000),
                    PhotoVerificationKind.COUPLE,
                )
            val refused =
                assertFailsWith<VerificationException> {
                    service.submit(partner, SubmitPhotoVerificationRequestDto(partnerChallenge, partnerSlot.mediaAssetId), PhotoVerificationKind.COUPLE)
                }
            assertEquals("PHOTO_VERIFICATION_PENDING", refused.code)
        }

    @Test
    fun approvalAfterTheCoupleUnlinkedIsRefused() =
        runBlocking {
            val (_, owner, partner) = linkedCouple()
            val service = service()
            service.submitCouple(owner)
            val attemptId = dataSource.latestCoupleAttemptId(owner)
            assertTrue(JdbcProfileLinkRepository(dataSource).unlinkCurrent(partner))
            // The unlink itself closes the pair's open attempt (V173 trigger), so it leaves the queue.
            assertEquals("expired", dataSource.attemptStatus(attemptId))

            val refused = assertFailsWith<VerificationException> { service.approve(attemptId.toString(), "senior-1", null) }
            assertEquals("PHOTO_VERIFICATION_NOT_PENDING", refused.code)
            assertFalse(dataSource.linkIsCoupleVerified(owner, partner))
            assertEquals("expired", dataSource.attemptStatus(attemptId))
        }

    @Test
    fun aPendingSelfieDoesNotSurviveAnUnlinkAndRelink() =
        runBlocking {
            val (viewer, owner, partner) = linkedCouple()
            val service = service()
            assertEquals(PhotoVerificationStatus.PENDING, service.submitCouple(owner))
            val attemptId = dataSource.latestCoupleAttemptId(owner)
            val selfieId = assertNotNull(dataSource.attemptSelfieId(attemptId))

            val links = JdbcProfileLinkRepository(dataSource)
            assertTrue(links.unlinkCurrent(owner))
            val invite = links.createInvitation(partner, owner) { UUID.randomUUID() }
            links.acceptInvitation(owner, invite.linkId) { UUID.randomUUID() }

            // A selfie from the previous link is nothing to the new one, on either hub.
            assertEquals(PhotoVerificationStatus.NONE, service.status(owner, PhotoVerificationKind.COUPLE).status)
            assertEquals(PhotoVerificationStatus.NONE, service.status(partner, PhotoVerificationKind.COUPLE).status)
            val refused = assertFailsWith<VerificationException> { service.approve(attemptId.toString(), "senior-1", null) }
            assertEquals("PHOTO_VERIFICATION_NOT_PENDING", refused.code)
            assertFalse(dataSource.linkIsCoupleVerified(owner, partner))
            assertFalse(gridCoupleVerified(viewer, owner))
            // Closed with a decision time, so the retention sweep removes the selfie.
            val due =
                JdbcPhotoVerificationRepository(dataSource)
                    .selfiesDueForPurge(decidedBefore = Instant.now().plusSeconds(60), abandonedBefore = Instant.now().minusSeconds(3_600), limit = 50)
            assertTrue(due.any { it.mediaAssetId == selfieId })
        }

    @Test
    fun aPendingSelfieWithAnEarlierPartnerNeverBlocksTheNextChallenge() =
        runBlocking {
            val (_, owner, partner) = linkedCouple()
            val service = service()
            assertEquals(PhotoVerificationStatus.PENDING, service.submitCouple(owner))

            val links = JdbcProfileLinkRepository(dataSource)
            assertTrue(links.unlinkCurrent(partner))
            val next = dataSource.insertVerificationUser("Next")
            dataSource.addProfilePhoto(next, sortOrder = 0)
            val invite = links.createInvitation(owner, next) { UUID.randomUUID() }
            links.acceptInvitation(next, invite.linkId) { UUID.randomUUID() }

            assertEquals(PhotoVerificationStatus.NONE, service.status(owner, PhotoVerificationKind.COUPLE).status)
            assertEquals(
                PhotoVerificationStatus.CHALLENGE,
                service.requestChallenge(owner, PhotoVerificationKind.COUPLE).status,
            )
        }

    @Test
    fun aMainPhotoReorderClearsThatPersonsBadgeAndTheCoupleBadge() =
        runBlocking {
            val (viewer, owner, partner) = linkedCouple()
            val second = dataSource.addProfilePhoto(owner, sortOrder = 1)
            val service = service()
            faces = 1
            service.verifySingle(owner)
            service.verifySingle(partner)
            faces = 2
            service.verifyCouple(owner)
            assertTrue(gridCoupleVerified(viewer, owner))

            // The second photo becomes the main one.
            dataSource.moveToFront(owner, second)

            assertNull(dataSource.profileVerifiedAt(owner))
            assertFalse(dataSource.linkIsCoupleVerified(owner, partner))
            assertFalse(gridCoupleVerified(viewer, partner))
            // The partner's own badge stays: their main photo did not change.
            assertNotNull(dataSource.profileVerifiedAt(partner))
            // Nothing special to do: both flows read as "start again".
            assertEquals(PhotoVerificationStatus.NONE, service.status(owner).status)
            assertEquals(PhotoVerificationStatus.NONE, service.status(owner, PhotoVerificationKind.COUPLE).status)
        }

    @Test
    fun aChangeBelowTheMainPhotoClearsNothing() =
        runBlocking {
            val (viewer, owner, partner) = linkedCouple()
            val service = service()
            faces = 1
            service.verifySingle(owner)
            faces = 2
            service.verifyCouple(owner)

            val extra = dataSource.addProfilePhoto(owner, sortOrder = 3)
            dataSource.execute("UPDATE media_album_items SET sort_order = 5 WHERE media_asset_id = ?", extra)
            dataSource.execute("UPDATE media_assets SET deleted_at = now() WHERE id = ?", extra)

            assertNotNull(dataSource.profileVerifiedAt(owner))
            assertTrue(dataSource.linkIsCoupleVerified(owner, partner))
            assertTrue(gridCoupleVerified(viewer, owner))
        }

    @Test
    fun aPendingUploadAtTheFrontClearsOnlyOnceItIsApproved() =
        runBlocking {
            val (_, owner, partner) = linkedCouple()
            val service = service()
            faces = 1
            service.verifySingle(owner)
            faces = 2
            service.verifyCouple(owner)

            // Under moderation it is not the main photo yet (the Grid does not show it).
            val pending = dataSource.addProfilePhoto(owner, sortOrder = 0, moderationStatus = "pending", addedAt = Instant.now().plusSeconds(60))
            assertNotNull(dataSource.profileVerifiedAt(owner))
            assertTrue(dataSource.linkIsCoupleVerified(owner, partner))

            dataSource.execute("UPDATE media_assets SET moderation_status = 'approved' WHERE id = ?", pending)
            assertNull(dataSource.profileVerifiedAt(owner))
            assertFalse(dataSource.linkIsCoupleVerified(owner, partner))
        }

    @Test
    fun deletingAPartnerClosesTheOpenAttemptAndMarksItsSelfieForPurge() =
        runBlocking {
            val (_, owner, partner) = linkedCouple()
            service().submitCouple(owner)
            val attemptId = dataSource.latestCoupleAttemptId(owner)
            val selfieId = assertNotNull(dataSource.attemptSelfieId(attemptId))

            JdbcAccountLifecycleRepository(
                dataSource,
                ContactBlockTokens.localDevelopment(),
                metInPersonAccountData = MetInPersonAccountData.localDevelopment(),
            ).deleteAccount(partner)

            assertEquals("expired", dataSource.attemptStatus(attemptId))
            // The selfie belongs to the owner, who is still here; it holds the deleted partner's face.
            val due =
                JdbcPhotoVerificationRepository(dataSource)
                    .selfiesDueForPurge(decidedBefore = clock.instant().minusSeconds(3_600), abandonedBefore = clock.instant().minusSeconds(3_600), limit = 50)
            assertTrue(due.any { it.mediaAssetId == selfieId }, "the couple selfie goes at the next sweep")
            assertFalse(dataSource.linkIsCoupleVerified(owner, partner))
            assertEquals(PhotoVerificationStatus.NONE, service().status(owner, PhotoVerificationKind.COUPLE).status)
        }

    @Test
    fun verifiedOnlyPartnerVisibilityOpensOnceTheViewerIsVerified() =
        runBlocking {
            val (viewer, owner, partner) = linkedCouple()
            dataSource.execute("UPDATE discovery_settings SET partner_visibility = 'verified_only' WHERE user_id = ?", owner)
            val service = service()
            val profiles = JdbcProfileRepository(dataSource)

            assertNull(assertNotNull(profiles.getPublicProfile(viewer, owner)).linkedPartnerUserId)
            faces = 1
            service.verifySingle(viewer)
            assertEquals(partner, assertNotNull(profiles.getPublicProfile(viewer, owner)).linkedPartnerUserId)

            service.revoke(viewer.toString(), "senior-1", "Selfie was not you.")
            assertNull(assertNotNull(profiles.getPublicProfile(viewer, owner)).linkedPartnerUserId)
        }

    /**
     * The badge pin and the Grid thumbnail must name the same photo, or a badge would survive a change
     * the Grid shows (or clear on one it does not): pynapli_main_profile_photo() against the hydration.
     */
    @Test
    fun theMainPhotoFunctionMatchesTheGridThumbnail() =
        runBlocking {
            val viewer = dataSource.insertVerificationUser("Viewer")
            val random = Random(17)
            val base = Instant.now().minusSeconds(86_400)
            val members =
                (0 until 24).map { index ->
                    dataSource.insertVerificationUser("M$index").also { member ->
                        repeat(random.nextInt(0, 5)) { photo ->
                            dataSource
                                .addProfilePhoto(
                                    member,
                                    sortOrder = random.nextInt(0, 3),
                                    moderationStatus = listOf("approved", "approved", "approved", "pending", "held").random(random),
                                    processingStatus = listOf("ready", "ready", "ready", "processing").random(random),
                                    // Ties on sort order and added_at are part of the rule.
                                    addedAt = base.plusSeconds(random.nextLong(0, 3) * 60 + photo % 2),
                                ).also { asset ->
                                    when (random.nextInt(0, 6)) {
                                        0 -> dataSource.execute("UPDATE media_album_items SET removed_at = now() WHERE media_asset_id = ?", asset)
                                        1 -> dataSource.execute("UPDATE media_assets SET deleted_at = now() WHERE id = ?", asset)
                                        else -> Unit
                                    }
                                }
                        }
                        if (random.nextBoolean()) dataSource.addPrivatePhoto(member)
                    }
                }
            val grid = dataSource.connection.use { it.hydrateGridCards(viewer, members) }
            members.forEach { member ->
                assertEquals(grid[member]?.thumbnailMediaAssetId, dataSource.mainProfilePhoto(member), "member $member")
            }
        }

    // --- flows ------------------------------------------------------------------------------------

    /** Viewer, owner and partner, the last two linked through the real invite flow, each with a main photo. */
    private suspend fun linkedCouple(): Triple<UUID, UUID, UUID> {
        val viewer = dataSource.insertVerificationUser("Viewer")
        val owner = dataSource.insertVerificationUser("Owner")
        val partner = dataSource.insertVerificationUser("Partner")
        dataSource.addProfilePhoto(owner, sortOrder = 0)
        dataSource.addProfilePhoto(partner, sortOrder = 0)
        val links = JdbcProfileLinkRepository(dataSource)
        val invite = links.createInvitation(owner, partner) { UUID.randomUUID() }
        links.acceptInvitation(partner, invite.linkId) { UUID.randomUUID() }
        return Triple(viewer, owner, partner)
    }

    private suspend fun PhotoVerificationService.submitCouple(userId: UUID): String {
        val challengeId = assertNotNull(requestChallenge(userId, PhotoVerificationKind.COUPLE).challenge).challengeId
        val slot =
            createSelfieUpload(
                userId,
                CreatePhotoVerificationUploadRequestDto(challengeId = challengeId, contentType = "image/jpeg", byteSize = 40_000),
                PhotoVerificationKind.COUPLE,
            )
        return submit(userId, SubmitPhotoVerificationRequestDto(challengeId, slot.mediaAssetId), PhotoVerificationKind.COUPLE).status
    }

    private suspend fun PhotoVerificationService.verifyCouple(userId: UUID) {
        assertEquals(PhotoVerificationStatus.PENDING, submitCouple(userId))
        approve(dataSource.latestCoupleAttemptId(userId).toString(), "senior-1", null)
    }

    private suspend fun PhotoVerificationService.verifySingle(userId: UUID) {
        val challengeId = assertNotNull(requestChallenge(userId).challenge).challengeId
        val slot =
            createSelfieUpload(
                userId,
                CreatePhotoVerificationUploadRequestDto(challengeId = challengeId, contentType = "image/jpeg", byteSize = 40_000),
            )
        submit(userId, SubmitPhotoVerificationRequestDto(challengeId, slot.mediaAssetId))
        approve(challengeId, "senior-1", null)
    }

    private fun gridCoupleVerified(
        viewer: UUID,
        owner: UUID,
    ): Boolean = assertNotNull(dataSource.connection.use { it.hydrateGridCards(viewer, listOf(owner)) }[owner]).coupleVerified

    /** The Swipe badge as the deck deals it: the hydration query plus the card mapper. */
    private fun swipeCoupleVerified(
        viewer: UUID,
        owner: UUID,
    ): Boolean {
        val hydration = assertNotNull(dataSource.connection.use { it.hydrateDeckCards(viewer, listOf(owner)) }[owner])
        val record =
            SwipeCardRecord(
                userId = owner,
                displayName = "Owner",
                displayAge = null,
                thumbnailMediaAssetId = hydration.thumbnailMediaAssetId,
                showDistance = false,
                distanceMeters = 0.0,
                linkedPartnerUserId = hydration.linkedPartnerUserId,
                linkedPartnerDisplayName = hydration.linkedPartnerDisplayName,
                linkedPartnerVerified = hydration.linkedPartnerVerified,
            )
        return SwipeDtoMapper(mediaAssetUrlResolver = null).cardToDto(record, rankToken = "t", online = false, onlineUserIds = emptySet()).coupleVerified
    }

    private fun service(): PhotoVerificationService =
        PhotoVerificationService(
            repository = JdbcPhotoVerificationRepository(dataSource),
            selfieMedia =
                MediaVerificationSelfieGateway(
                    repository = JdbcMediaRepository(dataSource),
                    uploadSigner = StaticMediaUploadSigner("gcs", "verification-test", "http://upload.test", clock = clock),
                    selfieUrlResolver = LocalMediaAssetUrlResolver("http://media.test"),
                    mediaAssetUrlResolver = LocalMediaAssetUrlResolver("http://media.test"),
                    objectDeleter = null,
                ),
            faceDetector = { faces },
            clock = clock,
        )
}

// --- fixtures (raw writes, each its own transaction, so the deferred triggers judge it at commit) ---

private fun DataSource.addProfilePhoto(
    userId: UUID,
    sortOrder: Int,
    moderationStatus: String = "approved",
    processingStatus: String = "ready",
    addedAt: Instant = Instant.now(),
): UUID = addPhoto(userId, "profile", sortOrder, moderationStatus, processingStatus, addedAt)

private fun DataSource.addPrivatePhoto(userId: UUID): UUID = addPhoto(userId, "private", 0, "approved", "ready", Instant.now())

private fun DataSource.addPhoto(
    userId: UUID,
    kind: String,
    sortOrder: Int,
    moderationStatus: String,
    processingStatus: String,
    addedAt: Instant,
): UUID {
    val assetId = UUID.randomUUID()
    connection.use { connection ->
        connection.autoCommit = false
        val albumId =
            connection
                .prepareStatement("SELECT id FROM media_albums WHERE owner_user_id = ? AND kind = ? LIMIT 1")
                .use { statement ->
                    statement.setObject(1, userId)
                    statement.setString(2, kind)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
                } ?: UUID.randomUUID().also { id ->
                connection
                    .prepareStatement(
                        "INSERT INTO media_albums (id, owner_user_id, kind, title, visibility_status) VALUES (?, ?, ?, 'Album', 'visible')",
                    ).use { statement ->
                        statement.setObject(1, id)
                        statement.setObject(2, userId)
                        statement.setString(3, kind)
                        statement.executeUpdate()
                    }
            }
        connection
            .prepareStatement(
                """
                INSERT INTO media_assets (
                    id, owner_user_id, media_type, storage_provider, storage_bucket,
                    storage_object_key, content_type, byte_size, processing_status, moderation_status, intended_album_kind
                )
                VALUES (?, ?, 'image', 'gcs', 'pynapli-local-media', ?, 'image/jpeg', 1024, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, assetId)
                statement.setObject(2, userId)
                statement.setString(3, "media/$assetId")
                statement.setString(4, processingStatus)
                statement.setString(5, moderationStatus)
                statement.setString(6, kind)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                "INSERT INTO media_album_items (album_id, media_asset_id, owner_user_id, sort_order, added_at) VALUES (?, ?, ?, ?, ?)",
            ).use { statement ->
                statement.setObject(1, albumId)
                statement.setObject(2, assetId)
                statement.setObject(3, userId)
                statement.setInt(4, sortOrder)
                statement.setTimestamp(5, Timestamp.from(addedAt))
                statement.executeUpdate()
            }
        connection.commit()
    }
    return assetId
}

/** One transaction, as a reorder is: [assetId] to the front, everything else of the user's one step back. */
private fun DataSource.moveToFront(
    userId: UUID,
    assetId: UUID,
) = execute(
    "UPDATE media_album_items SET sort_order = CASE WHEN media_asset_id = ? THEN 0 ELSE sort_order + 1 END WHERE owner_user_id = ?",
    assetId,
    userId,
)

private fun DataSource.execute(
    sql: String,
    vararg params: Any,
) {
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
}

private fun <T> DataSource.single(
    sql: String,
    vararg params: Any,
    read: (java.sql.ResultSet) -> T,
): T =
    connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rs ->
                check(rs.next()) { "no row" }
                read(rs)
            }
        }
    }

private fun DataSource.linkIsCoupleVerified(
    a: UUID,
    b: UUID,
): Boolean =
    single(
        "SELECT count(*) FROM user_profile_links WHERE couple_verified_at IS NOT NULL AND ((user_id = ? AND linked_user_id = ?) OR (user_id = ? AND linked_user_id = ?))",
        a,
        b,
        b,
        a,
    ) { rs -> rs.getInt(1) }.let { rows ->
        check(rows == 0 || rows == 2) { "a couple verification is on both rows or neither, found $rows" }
        rows == 2
    }

private fun DataSource.profileVerifiedAt(userId: UUID): Instant? = single("SELECT verified_at FROM profiles WHERE user_id = ?", userId) { rs -> rs.getTimestamp(1)?.toInstant() }

private fun DataSource.latestCoupleAttemptId(userId: UUID): UUID =
    single(
        "SELECT id FROM photo_verifications WHERE user_id = ? AND kind = 'couple' ORDER BY created_at DESC, id DESC LIMIT 1",
        userId,
    ) { rs -> rs.getObject(1, UUID::class.java) }

private fun DataSource.attemptStatus(attemptId: UUID): String = single("SELECT status FROM photo_verifications WHERE id = ?", attemptId) { rs -> rs.getString(1) }

private fun DataSource.attemptSelfieId(attemptId: UUID): UUID? = single("SELECT media_asset_id FROM photo_verifications WHERE id = ?", attemptId) { rs -> rs.getObject(1, UUID::class.java) }

private fun DataSource.mainProfilePhoto(userId: UUID): UUID? = single("SELECT pynapli_main_profile_photo(?)", userId) { rs -> rs.getObject(1, UUID::class.java) }
