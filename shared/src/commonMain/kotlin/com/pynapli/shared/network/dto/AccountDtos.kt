package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

@Serializable
data class AccountDataExportDto(
    val requestId: String,
    val status: String,
    val requestedAt: String,
    val completedAt: String? = null,
    val expiresAt: String? = null,
    val downloadUrl: String? = null,
    val message: String,
)

/**
 * SEC-1 step-up: the account's email and password, sent with an action that needs a recent sign-in
 * (linking a sign-in method, requesting a data export, deleting the account) when the account has a
 * password. Accounts without one need a session signed in within the last 10 minutes instead. Never
 * printed: [toString] redacts both.
 */
@Serializable
data class ReauthCredentialsDto(
    val email: String,
    val password: String,
) {
    override fun toString(): String = "ReauthCredentialsDto(email=<redacted>, password=<redacted>)"
}

/** `POST /v1/account/data-export`. The body is optional; [reauth] is required for accounts with a password. */
@Serializable
data class DataExportRequestDto(
    val reauth: ReauthCredentialsDto? = null,
)

@Serializable
data class DeleteAccountRequestDto(
    val confirmation: String,
    /** SEC-1 step-up, see [ReauthCredentialsDto]. */
    val reauth: ReauthCredentialsDto? = null,
)

@Serializable
data class DeleteAccountResponseDto(
    val deleted: Boolean,
    val revokedSessionCount: Int,
    val message: String,
)
