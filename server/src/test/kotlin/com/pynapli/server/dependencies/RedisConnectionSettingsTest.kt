package com.pynapli.server.dependencies

import com.pynapli.server.testsupport.TestRedisCa
import io.lettuce.core.SslVerifyMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SEC-6 (#57): what the Redis clients are built with. Nothing here opens a connection. */
class RedisConnectionSettingsTest {
    @Test
    fun thePasswordIsAppliedToTheUriAndTlsFollowsTheScheme() {
        val uri = RedisConnectionSettings("rediss://10.10.0.8:6378", password = "auth-string").redisUri()

        assertTrue(uri.isSsl)
        assertEquals(SslVerifyMode.FULL, uri.verifyMode)
        val credentials = uri.credentialsProvider.resolveCredentials().block()
        assertEquals("auth-string", credentials?.password?.concatToString())
    }

    @Test
    fun aLocalUrlStaysPlainWithNoPassword() {
        val uri = RedisConnectionSettings("redis://localhost:6379").redisUri()

        assertFalse(uri.isSsl)
        assertNull(
            uri.credentialsProvider
                .resolveCredentials()
                .block()
                ?.password,
        )
    }

    @Test
    fun aCaCertificateBuildsATlsContextThatTrustsIt() {
        val settings = RedisConnectionSettings("rediss://10.10.0.8:6378", password = "auth-string", tlsCaCertPem = TestRedisCa.PEM)
        val client = settings.createClient()
        try {
            // Parses the PEM the way a real handshake would, without a server.
            assertNotNull(
                client.options.sslOptions
                    .createSslContextBuilder()
                    .build(),
            )
        } finally {
            client.shutdown()
        }
    }
}
