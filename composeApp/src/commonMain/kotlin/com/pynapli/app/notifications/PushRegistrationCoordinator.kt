package com.pynapli.app.notifications

import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.core.result.map
import com.pynapli.shared.network.PynapliApiClient
import com.pynapli.shared.network.dto.RegisterPushDeviceRequestDto
import com.pynapli.shared.network.dto.UnregisterPushDeviceRequestDto
import com.pynapli.shared.settings.AppSettings

class PushRegistrationCoordinator(
    private val tokenProvider: PushTokenProvider,
    private val repository: PushDeviceRegistrationRepository,
    private val registrationStore: PushRegistrationStore,
    private val platform: String,
    private val appVersion: String,
    private val localeProvider: () -> String?,
    private val timezoneProvider: () -> String?,
    private val notificationsAllowed: () -> Boolean = { true },
    // MC-5: signing out clears every notification the account left in the OS tray.
    private val messageNotificationTray: MessageNotificationTray = NoOpMessageNotificationTray,
) {
    suspend fun syncAuthenticatedDevice(
        userId: String?,
        settings: AppSettings,
    ) {
        val currentUserId = userId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val token = tokenProvider.currentToken()?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val registration =
            PushDeviceRegistration(
                platform = platform,
                deviceToken = token,
                appVersion = appVersion,
                locale = localeProvider()?.trim()?.takeIf { it.isNotEmpty() },
                timezone = timezoneProvider()?.trim()?.takeIf { it.isNotEmpty() },
                notificationsEnabled = settings.anyPushCategoryEnabled && notificationsAllowed(),
            )
        val fingerprint = registration.fingerprint(currentUserId)
        if (registrationStore.currentFingerprint() == fingerprint) return

        when (repository.register(registration)) {
            is AppResult.Success ->
                registrationStore.save(
                    PushRegistrationSnapshot(
                        fingerprint = fingerprint,
                        platform = platform,
                        deviceToken = token,
                    ),
                )
            is AppResult.Failure -> Unit
        }
    }

    /**
     * SEC-7 (#7): call once the member is known to be signed out (sign-out, an invalidated session), never
     * while the stored session is still being restored. The server binds a device to the session that
     * registered it and turns it off when that session ends, but the fingerprint has no session in it, so
     * signing back in as the same person would match it and skip the registration, leaving the device on
     * the dead session: no pushes, safety alerts included. Forgetting it makes the next sign-in register
     * (and rebind) again. iOS has no unregister-on-logout hook yet, and Android's can fail offline.
     * MC-5: it then clears every notification this app posted (all kinds, [MessageNotificationTray.clearAccountNotifications]).
     * The store clears first, so the SEC-7 snapshot gate stops drawing new pushes before the sweep; a push already being
     * drawn at that moment can still land after it (best effort, not a guarantee).
     */
    fun forgetRegistration() {
        registrationStore.clear()
        messageNotificationTray.clearAccountNotifications()
    }

    suspend fun unregisterCurrentDevice() {
        val snapshot = registrationStore.currentSnapshot()
        val token =
            tokenProvider.currentToken()?.trim()?.takeIf { it.isNotEmpty() }
                ?: snapshot?.deviceToken
                ?: return
        val unregisterPlatform = snapshot?.platform ?: platform

        when (repository.unregister(unregisterPlatform, token)) {
            is AppResult.Success -> registrationStore.clear()
            is AppResult.Failure -> Unit
        }
    }
}

interface PushTokenProvider {
    suspend fun currentToken(): String?
}

interface PushRegistrationStore {
    fun currentSnapshot(): PushRegistrationSnapshot?

    fun currentFingerprint(): String? = currentSnapshot()?.fingerprint

    fun save(snapshot: PushRegistrationSnapshot)

    fun clear()
}

data class PushRegistrationSnapshot(
    val fingerprint: String,
    val platform: String,
    val deviceToken: String,
)

data class PushDeviceRegistration(
    val platform: String,
    val deviceToken: String,
    val appVersion: String?,
    val locale: String?,
    val timezone: String?,
    val notificationsEnabled: Boolean,
)

interface PushDeviceRegistrationRepository {
    suspend fun register(registration: PushDeviceRegistration): AppResult<Unit>

    suspend fun unregister(
        platform: String,
        deviceToken: String,
    ): AppResult<Unit>
}

class ApiPushDeviceRegistrationRepository(
    private val apiClient: PynapliApiClient,
) : PushDeviceRegistrationRepository {
    override suspend fun register(registration: PushDeviceRegistration): AppResult<Unit> =
        apiClient
            .registerPushDevice(
                RegisterPushDeviceRequestDto(
                    platform = registration.platform,
                    deviceToken = registration.deviceToken,
                    appVersion = registration.appVersion,
                    locale = registration.locale,
                    timezone = registration.timezone,
                    notificationsEnabled = registration.notificationsEnabled,
                ),
            ).map { value -> Unit }

    override suspend fun unregister(
        platform: String,
        deviceToken: String,
    ): AppResult<Unit> =
        apiClient.unregisterPushDevice(
            UnregisterPushDeviceRequestDto(
                platform = platform,
                deviceToken = deviceToken,
            ),
        )
}

private fun PushDeviceRegistration.fingerprint(userId: String): String =
    listOf(
        userId,
        platform,
        deviceToken,
        appVersion.orEmpty(),
        locale.orEmpty(),
        timezone.orEmpty(),
        notificationsEnabled.toString(),
    ).joinToString(separator = "\u001f")
