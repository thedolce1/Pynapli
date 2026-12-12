package com.pynapli.shared.network

interface AccessTokenProvider {
    suspend fun accessToken(): String?
}

class StaticAccessTokenProvider(
    private val token: String?,
) : AccessTokenProvider {
    override suspend fun accessToken(): String? = token
}

const val APP_CHECK_HEADER = "X-Firebase-AppCheck"

/** SEC-5 (#25): the shell's declared platform ("android", "ios", "web", "desktop"), sent on every request. */
const val CLIENT_PLATFORM_HEADER = "X-Pynapli-Platform"

fun interface AppCheckTokenProvider {
    suspend fun appCheckToken(): String?

    /**
     * SEC-5 (#25): the platform this shell declares in [CLIENT_PLATFORM_HEADER]. The server lets a
     * request without a token through only for a platform whose App Check provider is not wired yet
     * (iOS, web); null declares nothing and is always enforced.
     */
    val clientPlatform: String?
        get() = null
}

object NoAppCheckTokenProvider : AppCheckTokenProvider {
    override suspend fun appCheckToken(): String? = null
}

/**
 * SEC-5 (#25): a shell with no App Check provider yet (iOS until App Attest, web until reCAPTCHA
 * Enterprise, the dev-only desktop shell) that still declares its platform.
 */
class PlatformOnlyAppCheckTokenProvider(
    override val clientPlatform: String,
) : AppCheckTokenProvider {
    override suspend fun appCheckToken(): String? = null
}

class StaticAppCheckTokenProvider(
    private val token: String?,
) : AppCheckTokenProvider {
    override suspend fun appCheckToken(): String? = token
}
