package com.pynapli.server.account

import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountDataExportProcessorTest {
    private val now = Instant.parse("2026-05-31T12:00:00Z")
    private val userId = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
    private val requestId = UUID.fromString("00000000-0000-0000-0000-0000000000b1")

    @Test
    fun processNextPendingBuildsStoresAndMarksReady() =
        runBlocking {
            val repository = FakeRepo(pending = exportRecord("processing"))
            val storage = FakeStorage(StoredExport("https://dl.example/$requestId", now.plusSeconds(600)))
            val processor = AccountDataExportProcessor(repository, FakeArchiver(), storage, Clock.fixed(now, ZoneOffset.UTC))

            assertTrue(processor.processNextPending())

            assertEquals(userId, storage.storedForUser)
            assertEquals(requestId, repository.readyId)
            assertEquals("https://dl.example/$requestId", repository.readyUrl)
            assertEquals(now, repository.readyCompletedAt)
            assertNull(repository.failedId)
            assertTrue(storage.deleted.isEmpty(), "a ready archive is never deleted")
        }

    @Test
    fun processNextPendingReturnsFalseWhenNonepending() =
        runBlocking {
            val processor = AccountDataExportProcessor(FakeRepo(pending = null), FakeArchiver(), FakeStorage(), Clock.fixed(now, ZoneOffset.UTC))
            assertFalse(processor.processNextPending())
        }

    @Test
    fun claimsWithTheConfiguredLeasePolicy() =
        runBlocking {
            val repository = FakeRepo(pending = null)
            val processor =
                AccountDataExportProcessor(
                    repository,
                    FakeArchiver(),
                    FakeStorage(),
                    Clock.fixed(now, ZoneOffset.UTC),
                    staleAfter = Duration.ofMinutes(5),
                    maxAttempts = 2,
                )

            processor.processNextPending()

            assertEquals(Duration.ofMinutes(5) to 2, repository.claimedWith)
        }

    @Test
    fun failAbandonedUsesTheUserFacingMessage() =
        runBlocking {
            val repository = FakeRepo(pending = null)
            AccountDataExportProcessor(repository, FakeArchiver(), FakeStorage(), Clock.fixed(now, ZoneOffset.UTC)).failAbandoned()

            assertEquals(AccountDataExportProcessor.EXPORT_FAILED_MESSAGE, repository.abandonedMessage)
        }

    @Test
    fun archiveFailureMarksExportFailed() =
        runBlocking {
            val repository = FakeRepo(pending = exportRecord("processing"))
            val failingArchiver =
                object : AccountDataExportArchiver {
                    override suspend fun buildArchive(userId: UUID): ExportArchive = throw IllegalStateException("relation \"profiles\" does not exist at /srv/pynapli")
                }
            val processor = AccountDataExportProcessor(repository, failingArchiver, FakeStorage(), Clock.fixed(now, ZoneOffset.UTC))

            assertTrue(processor.processNextPending())

            assertEquals(requestId, repository.failedId)
            // The exception text stays in the log; the user sees only the generic message.
            assertEquals(AccountDataExportProcessor.EXPORT_FAILED_MESSAGE, repository.failedMessage)
            assertNull(repository.readyId)
        }

    @Test
    fun sec3AnArchiveBuiltForAnAccountDeletedMeanwhileIsDeleted() =
        runBlocking {
            // The row left 'processing' meanwhile: account deletion expired it (and may already have
            // recorded the archive as purged before this run wrote it).
            val repository = FakeRepo(pending = exportRecord("processing"), readyReturnsNull = true, currentStatus = "expired")
            val storage = FakeStorage()
            AccountDataExportProcessor(repository, FakeArchiver(), storage, Clock.fixed(now, ZoneOffset.UTC)).processNextPending()

            assertEquals(listOf(userId to requestId), storage.deleted)
            assertEquals(listOf(requestId), repository.requeued)
            assertEquals(listOf(requestId), repository.archiveDeleted)
        }

    @Test
    fun sec3AFailedDiscardStaysQueuedForTheArchivePurge() =
        runBlocking {
            val repository = FakeRepo(pending = exportRecord("processing"), readyReturnsNull = true, currentStatus = "expired")
            val storage = FakeStorage(failDeletesOf = setOf(requestId))
            AccountDataExportProcessor(repository, FakeArchiver(), storage, Clock.fixed(now, ZoneOffset.UTC)).processNextPending()

            assertEquals(listOf(requestId), repository.requeued, "requeued so the worker retries the delete")
            assertTrue(repository.archiveDeleted.isEmpty())
        }

    @Test
    fun sec3AStaleRunNeverDeletesTheArchiveOfTheRunThatReclaimedIt() =
        runBlocking {
            // This run went stale; another run re-claimed the request and marked it ready. The archive
            // key is per request, so deleting it would kill the member's live download link.
            listOf("ready", "processing").forEach { status ->
                val repository = FakeRepo(pending = exportRecord("processing"), readyReturnsNull = true, currentStatus = status)
                val storage = FakeStorage()
                AccountDataExportProcessor(repository, FakeArchiver(), storage, Clock.fixed(now, ZoneOffset.UTC)).processNextPending()

                assertTrue(storage.deleted.isEmpty(), "status $status: a live archive must stay")
                assertTrue(repository.requeued.isEmpty())
            }
        }

    @Test
    fun sec3DeletedAccountArchivesAreDeletedAndAFailedDeleteIsRetried() =
        runBlocking {
            val other = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
            val repository = FakeRepo(pending = null, toPurge = mutableListOf(ExportArchiveRef(requestId, userId), ExportArchiveRef(other, userId)))
            val storage = FakeStorage(failDeletesOf = setOf(other))
            val processor = AccountDataExportProcessor(repository, FakeArchiver(), storage, Clock.fixed(now, ZoneOffset.UTC))

            assertEquals(1, processor.purgeDeletedAccountArchives())
            assertEquals(listOf(requestId), repository.archiveDeleted)

            // Storage recovers: the failed one goes on the next tick.
            storage.failDeletesOf = emptySet()
            assertEquals(1, processor.purgeDeletedAccountArchives())
            assertEquals(listOf(requestId, other), repository.archiveDeleted)
        }

    private fun exportRecord(status: String) = AccountDataExportRecord(requestId, userId, status, now, null, null, null, null)

    private inner class FakeArchiver : AccountDataExportArchiver {
        override suspend fun buildArchive(userId: UUID): ExportArchive = ExportArchive("export.json", "application/json", "{}".encodeToByteArray())
    }

    private inner class FakeStorage(
        private val stored: StoredExport = StoredExport("https://dl.example/x", Instant.MAX),
        var failDeletesOf: Set<UUID> = emptySet(),
    ) : AccountExportStorage {
        var storedForUser: UUID? = null
        val deleted = mutableListOf<Pair<UUID, UUID>>()

        override suspend fun delete(
            userId: UUID,
            requestId: UUID,
        ): Boolean {
            if (requestId in failDeletesOf) return false
            deleted += userId to requestId
            return true
        }

        override suspend fun store(
            userId: UUID,
            requestId: UUID,
            archive: ExportArchive,
        ): StoredExport {
            storedForUser = userId
            return stored
        }

        override suspend fun read(
            requestId: UUID,
            key: String,
        ): ExportArchive? = null
    }

    private inner class FakeRepo(
        var pending: AccountDataExportRecord?,
        private val toPurge: MutableList<ExportArchiveRef> = mutableListOf(),
        /** True: another run or the account deletion moved the row out of 'processing' first. */
        private val readyReturnsNull: Boolean = false,
        /** The row's status when the processor re-reads it after a refused markExportReady. */
        private val currentStatus: String? = null,
    ) : AccountLifecycleRepository {
        val archiveDeleted = mutableListOf<UUID>()
        val requeued = mutableListOf<UUID>()

        override suspend fun exportArchivesToPurge(
            limit: Int,
            userId: UUID?,
        ): List<ExportArchiveRef> = toPurge.filter { userId == null || it.userId == userId }.take(limit)

        override suspend fun requeueExportArchivePurge(requestId: UUID): Boolean {
            requeued += requestId
            return true
        }

        override suspend fun markExportArchiveDeleted(requestId: UUID): Boolean {
            archiveDeleted += requestId
            return toPurge.removeIf { it.requestId == requestId }
        }

        var readyId: UUID? = null
        var readyUrl: String? = null
        var readyCompletedAt: Instant? = null
        var failedId: UUID? = null
        var failedMessage: String? = null

        var claimedWith: Pair<Duration, Int>? = null
        var abandonedMessage: String? = null

        override suspend fun claimNextPendingExport(
            staleAfter: Duration,
            maxAttempts: Int,
        ): AccountDataExportRecord? {
            claimedWith = staleAfter to maxAttempts
            return pending?.also { pending = null }
        }

        override suspend fun failAbandonedExports(
            staleAfter: Duration,
            maxAttempts: Int,
            errorMessage: String,
        ): Int {
            abandonedMessage = errorMessage
            return 0
        }

        override suspend fun markExportReady(
            requestId: UUID,
            downloadUrl: String,
            completedAt: Instant,
            expiresAt: Instant,
        ): AccountDataExportRecord? {
            readyId = requestId
            readyUrl = downloadUrl
            readyCompletedAt = completedAt
            if (readyReturnsNull) return null
            return AccountDataExportRecord(requestId, userId, "ready", now, completedAt, expiresAt, downloadUrl, null)
        }

        override suspend fun markExportFailed(
            requestId: UUID,
            errorMessage: String,
        ): AccountDataExportRecord? {
            failedId = requestId
            failedMessage = errorMessage
            return null
        }

        override suspend fun latestDataExportRequest(userId: UUID): AccountDataExportRecord? = throw NotImplementedError()

        override suspend fun createDataExportRequest(userId: UUID): AccountDataExportRecord = throw NotImplementedError()

        override suspend fun deleteAccount(userId: UUID): AccountDeletionResult? = throw NotImplementedError()

        override suspend fun exportRequestById(requestId: UUID): AccountDataExportRecord? = currentStatus?.let { exportRecord(it) }
    }
}
