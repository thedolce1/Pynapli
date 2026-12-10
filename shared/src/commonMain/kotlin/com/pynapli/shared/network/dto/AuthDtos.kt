package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

@Serializable
data class EmailSignupRequestDto(
    val email: String,
    val password: String,
    val birthdate: String? = null,
    val confirmedAdult: Boolean = false,
    val acceptedTerms: Boolean = false,
    val acceptedPrivacy: Boolean = false,
    val deviceId: String? = null,
    val platform: String? = null,
    val appVersion: String? = null,
)

@Serializable
data class EmailLoginRequestDto(
    val email: String,
    val password: String,
    val deviceId: String? = null,
    val platform: String? = null,
    val appVersion: String? = null,
)

@Serializable
data class RefreshSessionRequestDto(
    val refreshToken: String,
)

@Serializable
data class AuthSessionDto(
    val accessToken: String,
    val refreshToken: String,
    val user: AuthUserDto,
)

@Serializable
data class AuthUserDto(
    val userId: String,
    val status: String,
)

@Serializable
data class LogoutResponseDto(
    val loggedOut: Boolean,
)

@Serializable
data class PasswordResetRequestDto(
    val email: String,
    val deviceId: String? = null,
)

/**
 * [resetRequestId] (SEC-1): an opaque handle for this request, returned whether or not the address has
 * an account. The emailed code only works together with it, so the client carries it to
 * [PasswordResetDto]. Each request gets a new handle, bound to its own code.
 */
@Serializable
data class PasswordResetRequestedDto(
    val sent: Boolean,
    val resetRequestId: String? = null,
)

/** [resetRequestId]: the handle from [PasswordResetRequestedDto]; without it no code is accepted. */
@Serializable
data class PasswordResetDto(
    val email: String,
    val code: String,
    val newPassword: String,
    val resetRequestId: String? = null,
)

@Serializable
data class PasswordChangeDto(
    val currentPassword: String,
    val newPassword: String,
)

@Serializable
data class PasswordChangedDto(
    val changed: Boolean,
)

/** One live session. Platform is what the app reported at sign-in ("android", "ios", "web", "desktop"). */
@Serializable
data class SignedInDeviceDto(
    val sessionId: String,
    val platform: String? = null,
    val appVersion: String? = null,
    val signedInAt: String,
    val lastActiveAt: String,
    val current: Boolean = false,
)

@Serializable
data class SignedInDevicesDto(
    val devices: List<SignedInDeviceDto>,
)

@Serializable
data class SignedOutDevicesDto(
    val signedOut: Int,
)
