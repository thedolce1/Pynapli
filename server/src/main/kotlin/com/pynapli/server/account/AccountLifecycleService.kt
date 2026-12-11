package com.pynapli.server.account

import com.pynapli.server.auth.AccountSecurityNotice
import com.pynapli.server.auth.AccountSecurityNotices
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safety.RateLimitedAction
import com.pynapli.shared.network.dto.AccountDataExportDto
import com.pynapli.shared.network.dto.DeleteAccountResponseDto
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.util.UUID

class AccountLifecycleService(
    private val repository: AccountLifecycleRepository,
    private val exportStorage: AccountExportStorage? = null,
    private val clock: Clock = Clock.systemUTC(),
    /**
     * Revokes the deleted account's Apple grants after the deletion committed (Apple requires it);
     * off the request path and best-effort ([com.pynapli.server.auth.social.AppleGrantRevoker]).
     */
    private val revokeAppleGrants: ((List<com.pynapli.server.auth.social.SealedAppleToken>) -> Unit)? = null,
    // S2-7 second review: a member deleted while online sends the surfaces that showed them an ordinary
    // "went offline", so no watcher keeps their dot on "online" (null: no hook).
    private val presenceEligibilityLoss: com.pynapli.server.presence.PresenceEligibilityLossNotifier? = null,
    // SEC-1 review: the DATA_EXPORT budget is charged here, only when an export is actually created
    // (after the step-up passed), so a challenge or a mistyped password never spends it.
    private val rateLimitService: RateLimitService? = null,
    // SEC-1 review: the neutral notice to the account's inbox when a typed password approved an export
    // or the deletion (null: none sent).
    private val securityNotices: AccountSecurityNotices? = null,
) {
    /**
     * The latest export's status, never its download link (SEC-1 review): the link is the whole account,
     * so it is handed out only behind the step-up ([dataExportLink]).
     */
    suspend fun latestDataExportRequest(userId: UUID): AccountDataExportDto? = repository.latestDataExportRequest(userId)?.toDto(includeLink = false)

    /**
     * Creates an export. The caller has already passed the step-up; [verifiedAddress] is the address it
     * checked (a typed password), which gets a notice, or null (a fresh Google/Apple sign-in).
     */
    suspend fun requestDataExport(
        userId: UUID,
        verifiedAddress: String? = null,
    ): AccountDataExportDto {
        chargeExportBudget(userId)
        val created = repository.createDataExportRequest(userId)
        securityNotices?.sendLater(verifiedAddress, AccountSecurityNotice.DATA_EXPORT_REQUESTED)
        return created.toDto(includeLink = false)
    }

    /**
     * The latest export with its download link, for a caller that has just passed the step-up. Only a
     * live `ready` export has one; anything else is EXPORT_NOT_FOUND (the app refreshes the status).
     */
    suspend fun dataExportLink(userId: UUID): AccountDataExportDto {
        val dto = repository.latestDataExportRequest(userId)?.toDto(includeLink = true)
        if (dto?.status != "ready" || dto.downloadUrl == null) throw AccountLifecycleException("EXPORT_NOT_FOUND")
        return dto
    }

    // Same subject and fail-open behaviour the request plugin used: Redis trouble must not block exports.
    private suspend fun chargeExportBudget(userId: UUID) {
        val limiter = rateLimitService ?: return
        val decision =
            try {
                limiter.checkSubject("user:$userId", RateLimitedAction.DATA_EXPORT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return
            }
        if (!decision.allowed) throw AccountLifecycleException("RATE_LIMITED")
    }

    /**
     * Serves a locally stored export to whoever holds its download link ([key] is the link's secret).
     * Only an unexpired `ready` export with a matching key is returned; every other case throws
     * `EXPORT_NOT_FOUND`, so a wrong key reveals nothing.
     */
    suspend fun downloadExport(
        requestIdText: String,
        key: String,
    ): ExportArchive {
        val storage = exportStorage ?: throw AccountLifecycleException("EXPORT_NOT_FOUND")
        val requestId = runCatching { UUID.fromString(requestIdText) }.getOrElse { throw AccountLifecycleException("INVALID_ID") }
        val record = repository.exportRequestById(requestId) ?: throw AccountLifecycleException("EXPORT_NOT_FOUND")
        if (record.status != "ready" || record.isPastExpiry()) throw AccountLifecycleException("EXPORT_NOT_FOUND")
        return storage.read(requestId, key) ?: throw AccountLifecycleException("EXPORT_NOT_FOUND")
    }

    /** [verifiedAddress]: as for [requestDataExport]; a typed password gets the deletion notice. */
    suspend fun deleteAccount(
        userId: UUID,
        confirmation: String,
        verifiedAddress: String? = null,
    ): DeleteAccountResponseDto {
        if (confirmation.trim() != DELETE_CONFIRMATION) {
            throw AccountLifecycleException("INVALID_ACCOUNT_DELETE_CONFIRMATION")
        }

        // Read before the deletion: afterwards the account is on no surface and its presence is ended.
        val liveSurfaces = presenceEligibilityLoss?.liveSurfacesBeforeDeletion(userId)
        val result =
            repository.deleteAccount(userId)
                ?: throw AccountLifecycleException("ACCOUNT_ALREADY_DELETED")
        if (result.appleTokens.isNotEmpty()) runCatching { revokeAppleGrants?.invoke(result.appleTokens) }
        // SEC-3 finding 53: this account's export archives go now (best-effort; the export worker
        // retries, and owns every other account's backlog so this request never waits on it).
        exportStorage?.let { storage ->
            try {
                AccountExportArchivePurger(repository, storage).purge(userId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Retried by the export worker.
            }
        }
        liveSurfaces?.let { presenceEligibilityLoss?.afterDeletion(userId, it) }
        securityNotices?.sendLater(verifiedAddress, AccountSecurityNotice.ACCOUNT_DELETED)

        return DeleteAccountResponseDto(
            deleted = true,
            revokedSessionCount = result.revokedSessionCount,
            message = "Your account has been deleted and removed from discovery.",
        )
    }

    private fun AccountDataExportRecord.isPastExpiry(): Boolean = expiresAt?.let { !clock.instant().isBefore(it) } ?: false

    private fun AccountDataExportRecord.toDto(includeLink: Boolean): AccountDataExportDto {
        // Nothing moves rows from 'ready' to 'expired', so report a lapsed link as expired here
        // rather than hand the app a dead URL.
        val effectiveStatus = if (status == "ready" && isPastExpiry()) "expired" else status
        return AccountDataExportDto(
            requestId = id.toString(),
            status = effectiveStatus,
            requestedAt = requestedAt.toString(),
            completedAt = completedAt?.toString(),
            expiresAt = expiresAt?.toString(),
            downloadUrl = downloadUrl.takeIf { includeLink && effectiveStatus == "ready" },
            message = messageForExportStatus(effectiveStatus, errorMessage),
        )
    }

    private fun messageForExportStatus(
        status: String,
        errorMessage: String?,
    ): String =
        when (status) {
            "requested" -> "Your data export request has been received."
            "processing" -> "Your data export is being prepared."
            "ready" -> "Your data export is ready."
            "failed" -> errorMessage ?: "Your data export could not be prepared."
            "expired" -> "Your previous data export has expired."
            else -> "Your data export status is available."
        }

    companion object {
        const val DELETE_CONFIRMATION = "DELETE"
    }
}

class AccountLifecycleException(
    val code: String,
) : RuntimeException(code)
