package com.pynapli.shared.network

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.AccountDataExportDto
import com.pynapli.shared.network.dto.DeleteAccountRequestDto
import com.pynapli.shared.network.dto.DeleteAccountResponseDto
import com.pynapli.shared.network.dto.ReauthCredentialsDto

/**
 * Account slice of the API surface, split out of the monolithic [PynapliApiClient]
 * (which now composes the per-feature interfaces). Covers data-export requests and
 * account deletion. Signatures are unchanged.
 */
interface AccountApi {
    suspend fun getLatestDataExportRequest(): AppResult<AccountDataExportDto?>

    /**
     * SEC-1 step-up: [reauth] is the member's email + password when the account has one. Without it the
     * server answers `REAUTH_REQUIRED` (403) for a password account, or `RECENT_SIGN_IN_REQUIRED` once a
     * password-less session is over 10 minutes old.
     */
    suspend fun requestDataExport(reauth: ReauthCredentialsDto? = null): AppResult<AccountDataExportDto>

    /**
     * SEC-1 review: the ready export with its `downloadUrl`, behind the same step-up as
     * [requestDataExport] (the status read never carries the link). `EXPORT_NOT_FOUND` (404) when no
     * export is ready any more.
     */
    suspend fun requestDataExportLink(reauth: ReauthCredentialsDto? = null): AppResult<AccountDataExportDto>

    suspend fun deleteAccount(request: DeleteAccountRequestDto): AppResult<DeleteAccountResponseDto>
}
