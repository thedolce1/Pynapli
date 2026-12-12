package com.pynapli.server.account

import com.pynapli.server.presence.PresenceBroadcaster
import com.pynapli.server.presence.PresenceEligibilityLossNotifier
import com.pynapli.server.presence.PresenceRepository
import com.pynapli.server.presence.PresenceService
import com.pynapli.server.presence.PresenceState
import com.pynapli.server.presence.PresenceSurface
import com.pynapli.server.presence.PresenceSurfaceEligibility
import com.pynapli.server.presence.PresenceTransition
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class AccountLifecycleServiceTest {
    @Test
    fun requestDataExportReturnsRequestedStatusMessage() =
        runBlocking {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000901")
            val repository = FakeAccountLifecycleRepository()
            val service = AccountLifecycleService(repository)

            val result = service.requestDataExport(userId)

            assertEquals("requested", result.status)
            assertEquals("Your data export request has been received.", result.message)
            assertEquals(userId, repository.lastExportUserId)
        }

    @Test
    fun deleteAccountRequiresExplicitConfirmation() =
        runBlocking {
            val repository = FakeAccountLifecycleRepository()
            val service = AccountLifecycleService(repository)

            val error =
                assertFailsWith<AccountLifecycleException> {
                    service.deleteAccount(UUID.randomUUID(), "delete")
                }

            assertEquals("INVALID_ACCOUNT_DELETE_CONFIRMATION", error.code)
            assertEquals(null, repository.lastDeletedUserId)
        }

    @Test
    fun deleteAccountReturnsRevokedSessionCount() =
        runBlocking {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000902")
            val repository =
                FakeAccountLifecycleRepository(
                    deleteResult = AccountDeletionResult(userId = userId, revokedSessionCount = 3),
                )
            val service = AccountLifecycleService(repository)

            val result = service.deleteAccount(userId, "DELETE")

            assertEquals(true, result.deleted)
            assertEquals(3, result.revokedSessionCount)
            assertEquals(userId, repository.lastDeletedUserId)
        }

    @Test
    fun sec3DeletingTheAccountDeletesItsExportArchives() =
        runBlocking {
            val userId = UUID.fromString("00000000-0000-0000-0000-000000000905")
            val requestId = UUID.fromString("00000000-0000-0000-0000-000000000906")
            // Another deleted account's archive is still queued (its storage delete keeps failing).
            val otherUser = UUID.fromString("00000000-0000-0000-0000-000000000907")
            val otherRequest = UUID.fromString("00000000-0000-0000-0000-000000000908")
            val repository =
                FakeAccountLifecycleRepository(
                    archivesToPurge = mutableListOf(ExportArchiveRef(otherRequest, otherUser), ExportArchiveRef(requestId, userId)),
                )
            val storage = InMemoryExportStorage()

            AccountLifecycleService(repository, exportStorage = storage).deleteAccount(userId, "DELETE")

            // Only this account's archive is deleted inline; the backlog is the export worker's.
            assertEquals(listOf(userId to requestId), storage.deleted)
            assertEquals(listOf(requestId), repository.archiveDeleted)
        }

    @Test
    fun downloadExportReturnsReadyArchiveForTheLinkKey() =
        runBlocking {
            val archive = downloadService().downloadExport(READY_EXPORT_ID.toString(), LINK_KEY)

            assertEquals("archive", archive.bytes.decodeToString())
        }

    @Test
    fun downloadExportRejectsAWrongKey() =
        runBlocking {
            val error =
                assertFailsWith<AccountLifecycleException> {
                    downloadService().downloadExport(READY_EXPORT_ID.toString(), "f".repeat(64))
                }

            assertEquals("EXPORT_NOT_FOUND", error.code)
        }

    @Test
    fun lapsedReadyExportIsReportedExpiredWithoutALink() =
        runBlocking {
            val afterExpiry = Clock.fixed(EXPORT_EXPIRES_AT, ZoneOffset.UTC)
            val service =
                AccountLifecycleService(
                    repository = FakeAccountLifecycleRepository(exportById = readyExport(), latestExport = readyExport()),
                    clock = afterExpiry,
                )

            val status = assertNotNull(service.latestDataExportRequest(EXPORT_OWNER))

            assertEquals("expired", status.status)
            assertNull(status.downloadUrl)
        }

    @Test
    fun liveReadyExportKeepsItsLinkButOnlyTheSteppedUpLinkCallHandsItOut() =
        runBlocking {
            val service =
                AccountLifecycleService(
                    repository = FakeAccountLifecycleRepository(latestExport = readyExport()),
                    clock = Clock.fixed(EXPORT_EXPIRES_AT.minusSeconds(60), ZoneOffset.UTC),
                )

            // SEC-1 review: the status read never carries the link (a stolen session alone sees status only).
            val status = assertNotNull(service.latestDataExportRequest(EXPORT_OWNER))
            assertEquals("ready", status.status)
            assertNull(status.downloadUrl)

            val link = service.dataExportLink(EXPORT_OWNER)
            assertEquals("ready", link.status)
            assertEquals(readyExport().downloadUrl, link.downloadUrl)
        }

    @Test
    fun aLapsedExportHasNoLinkToHandOut() =
        runBlocking {
            val service =
                AccountLifecycleService(
                    repository = FakeAccountLifecycleRepository(latestExport = readyExport()),
                    clock = Clock.fixed(EXPORT_EXPIRES_AT, ZoneOffset.UTC),
                )

            val error = assertFailsWith<AccountLifecycleException> { service.dataExportLink(EXPORT_OWNER) }
            assertEquals("EXPORT_NOT_FOUND", error.code)
        }

    @Test
    fun downloadExportRefusesAnExpiredLink() =
        runBlocking {
            val afterExpiry = Clock.fixed(EXPORT_EXPIRES_AT, ZoneOffset.UTC)
            val error =
                assertFailsWith<AccountLifecycleException> {
                    downloadService(afterExpiry).downloadExport(READY_EXPORT_ID.toString(), LINK_KEY)
                }

            assertEquals("EXPORT_NOT_FOUND", error.code)
        }

    // S2-7 second review: deleting an account while online sends each surface that showed it an ordinary
    // "went offline". Read before the deletion: afterwards the account is on no surface and the route
    // ends its presence, so a read after the delete (or an online re-check) sends nothing and fails here.
    @Test
    fun deletingAnOnlineAccountSendsEverySurfaceThatShowedItAnOffline() =
        runBlocking {
            val userId = UUID.randomUUID()
            val presence = DeletionTestPresence(online = mutableSetOf(userId))
            var surfaces = setOf(PresenceSurface.GRID, PresenceSurface.SWIPE)
            val repository = FakeAccountLifecycleRepository(onDelete = { surfaces = emptySet() })
            val broadcaster = PresenceBroadcaster()
            val received = mutableListOf<PresenceTransition>()
            coroutineScope {
                val collector = broadcaster.transitions.onEach { received += it }.launchIn(this)
                withTimeoutOrNull(2_000) { broadcaster.subscriptionCount.first { it > 0 } }
                val service =
                    AccountLifecycleService(
                        repository = repository,
                        presenceEligibilityLoss =
                            PresenceEligibilityLossNotifier(
                                eligibility = PresenceSurfaceEligibility { surfaces },
                                presenceService = PresenceService(presence),
                                broadcaster = broadcaster,
                                scope = this,
                                jitterMillis = { 0 },
                            ),
                    )

                service.deleteAccount(userId, "DELETE")
                // As the route does right after: presence ends.
                presence.online.clear()
                withTimeoutOrNull(2_000) { while (received.isEmpty()) delay(5) }
                delay(100)
                collector.cancel()
            }

            val transition = received.singleOrNull() ?: fail("expected one offline, got $received")
            assertEquals(userId.toString(), transition.userId)
            assertEquals(false, transition.online)
            assertTrue(transition.grid && transition.swipe, "both surfaces showed the member")
        }

    @Test
    fun deletingAnOnlineAccountThatHidesFromSomeoneSendsNothing() =
        runBlocking {
            // The deletion releases "Hide from people you know" before the offline would go out, so the
            // stream could no longer hold it back from the people hidden from (S2-7 third review).
            val userId = UUID.randomUUID()
            val presence = DeletionTestPresence(online = mutableSetOf(userId))
            val broadcaster = PresenceBroadcaster()
            val received = mutableListOf<PresenceTransition>()
            coroutineScope {
                val collector = broadcaster.transitions.onEach { received += it }.launchIn(this)
                withTimeoutOrNull(2_000) { broadcaster.subscriptionCount.first { it > 0 } }
                AccountLifecycleService(
                    repository = FakeAccountLifecycleRepository(),
                    presenceEligibilityLoss =
                        PresenceEligibilityLossNotifier(
                            eligibility = PresenceSurfaceEligibility { PresenceSurface.entries.toSet() },
                            presenceService = PresenceService(presence),
                            broadcaster = broadcaster,
                            scope = this,
                            jitterMillis = { 0 },
                            hidesFromAnyone = { it == userId },
                        ),
                ).deleteAccount(userId, "DELETE")
                presence.online.clear()
                delay(200)
                collector.cancel()
            }
            assertEquals(emptyList(), received)
        }

    @Test
    fun deletingAnOfflineAccountSendsNothing() =
        runBlocking {
            val broadcaster = PresenceBroadcaster()
            val received = mutableListOf<PresenceTransition>()
            coroutineScope {
                val collector = broadcaster.transitions.onEach { received += it }.launchIn(this)
                withTimeoutOrNull(2_000) { broadcaster.subscriptionCount.first { it > 0 } }
                AccountLifecycleService(
                    repository = FakeAccountLifecycleRepository(),
                    presenceEligibilityLoss =
                        PresenceEligibilityLossNotifier(
                            eligibility = PresenceSurfaceEligibility { PresenceSurface.entries.toSet() },
                            presenceService = PresenceService(DeletionTestPresence(online = mutableSetOf())),
                            broadcaster = broadcaster,
                            scope = this,
                            jitterMillis = { 0 },
                        ),
                ).deleteAccount(UUID.randomUUID(), "DELETE")
                delay(200)
                collector.cancel()
            }
            assertEquals(emptyList(), received)
        }

    private fun downloadService(clock: Clock = Clock.fixed(EXPORT_EXPIRES_AT.minusSeconds(60), ZoneOffset.UTC)) =
        AccountLifecycleService(
            repository = FakeAccountLifecycleRepository(exportById = readyExport()),
            exportStorage = InMemoryExportStorage(),
            clock = clock,
        )

    private fun readyExport() =
        AccountDataExportRecord(
            id = READY_EXPORT_ID,
            userId = EXPORT_OWNER,
            status = "ready",
            requestedAt = Instant.parse("2026-05-26T12:00:00Z"),
            completedAt = Instant.parse("2026-05-26T12:01:00Z"),
            expiresAt = EXPORT_EXPIRES_AT,
            downloadUrl = "http://localhost/v1/account/data-export/$READY_EXPORT_ID/download",
            errorMessage = null,
        )

    private companion object {
        val EXPORT_OWNER: UUID = UUID.fromString("00000000-0000-0000-0000-000000000903")
        val READY_EXPORT_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000904")
        val EXPORT_EXPIRES_AT: Instant = Instant.parse("2026-06-02T12:01:00Z")
        val LINK_KEY = "a".repeat(64)
    }
}

private class DeletionTestPresence(
    val online: MutableSet<UUID>,
) : PresenceRepository {
    override suspend fun heartbeat(userId: UUID): PresenceState = PresenceState(online = true, expiresInSeconds = 900)

    override suspend fun onlineUserIds(userIds: Collection<UUID>): Set<UUID> = userIds.filterTo(mutableSetOf()) { it in online }
}

private class InMemoryExportStorage : AccountExportStorage {
    val deleted = mutableListOf<Pair<UUID, UUID>>()

    override suspend fun delete(
        userId: UUID,
        requestId: UUID,
    ): Boolean {
        deleted += userId to requestId
        return true
    }

    override suspend fun store(
        userId: UUID,
        requestId: UUID,
        archive: ExportArchive,
    ): StoredExport = error("not used")

    override suspend fun read(
        requestId: UUID,
        key: String,
    ): ExportArchive? = ExportArchive("export.json", "application/json", "archive".encodeToByteArray()).takeIf { key == "a".repeat(64) }
}

private class FakeAccountLifecycleRepository(
    private val deleteResult: AccountDeletionResult? =
        AccountDeletionResult(
            userId = UUID.fromString("00000000-0000-0000-0000-000000000999"),
            revokedSessionCount = 1,
        ),
    private val exportById: AccountDataExportRecord? = null,
    private val latestExport: AccountDataExportRecord? = null,
    // Runs inside deleteAccount (the presence test drops the member's surfaces here, as the deletion does).
    private val onDelete: () -> Unit = {},
    private val archivesToPurge: MutableList<ExportArchiveRef> = mutableListOf(),
) : AccountLifecycleRepository {
    val archiveDeleted = mutableListOf<UUID>()

    override suspend fun exportArchivesToPurge(
        limit: Int,
        userId: UUID?,
    ): List<ExportArchiveRef> = archivesToPurge.filter { userId == null || it.userId == userId }.take(limit)

    override suspend fun markExportArchiveDeleted(requestId: UUID): Boolean {
        archiveDeleted += requestId
        return archivesToPurge.removeIf { it.requestId == requestId }
    }

    var lastExportUserId: UUID? = null
        private set
    var lastDeletedUserId: UUID? = null
        private set

    override suspend fun latestDataExportRequest(userId: UUID): AccountDataExportRecord? = latestExport

    override suspend fun createDataExportRequest(userId: UUID): AccountDataExportRecord {
        lastExportUserId = userId
        return AccountDataExportRecord(
            id = UUID.fromString("00000000-0000-0000-0000-000000000998"),
            userId = userId,
            status = "requested",
            requestedAt = Instant.parse("2026-05-26T12:00:00Z"),
            completedAt = null,
            expiresAt = null,
            downloadUrl = null,
            errorMessage = null,
        )
    }

    override suspend fun deleteAccount(userId: UUID): AccountDeletionResult? {
        lastDeletedUserId = userId
        onDelete()
        return deleteResult?.copy(userId = userId)
    }

    override suspend fun claimNextPendingExport(
        staleAfter: Duration,
        maxAttempts: Int,
    ): AccountDataExportRecord? = null

    override suspend fun failAbandonedExports(
        staleAfter: Duration,
        maxAttempts: Int,
        errorMessage: String,
    ): Int = 0

    override suspend fun markExportReady(
        requestId: UUID,
        downloadUrl: String,
        completedAt: Instant,
        expiresAt: Instant,
    ): AccountDataExportRecord? = null

    override suspend fun markExportFailed(
        requestId: UUID,
        errorMessage: String,
    ): AccountDataExportRecord? = null

    override suspend fun exportRequestById(requestId: UUID): AccountDataExportRecord? = exportById?.takeIf { it.id == requestId }
}
