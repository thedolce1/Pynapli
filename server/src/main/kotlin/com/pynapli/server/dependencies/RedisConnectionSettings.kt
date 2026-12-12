package com.pynapli.server.dependencies

import com.pynapli.server.config.ServerConfig
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.SslOptions

/**
 * How the server reaches Redis (SEC-6, #57): the URL, plus the AUTH password and the TLS CA kept
 * apart from it. The password comes from its own secret so it never sits in PYNAPLI_REDIS_URL (a plain
 * env var); the CA is the PEM a private Redis such as Memorystore signs its server certificate with.
 * Startup validation requires `rediss://` and a password in staging/production.
 *
 * Never log an instance of this class or its fields.
 */
class RedisConnectionSettings(
    val url: String,
    private val password: String? = null,
    private val tlsCaCertPem: String? = null,
) {
    /** The URI every client connects with: the URL, with the password applied when one is set. */
    internal fun redisUri(): RedisURI =
        RedisURI.create(url).also { uri ->
            password?.takeIf { it.isNotBlank() }?.let { uri.setAuthentication(it) }
        }

    /**
     * A client for these settings. With a CA certificate, TLS trusts exactly that CA (peer verification
     * stays as the URL asks, FULL by default; startup refuses `verifyPeer=NONE` outside local).
     */
    fun createClient(): RedisClient {
        val client = RedisClient.create(redisUri())
        val caBytes = tlsCaCertPem?.takeIf { it.isNotBlank() }?.toByteArray(Charsets.US_ASCII)
        if (caBytes != null) {
            val sslOptions =
                SslOptions
                    .builder()
                    .jdkSslProvider()
                    .trustManager(SslOptions.Resource { caBytes.inputStream() })
                    .build()
            client.setOptions(ClientOptions.builder().sslOptions(sslOptions).build())
        }
        return client
    }

    companion object {
        fun from(config: ServerConfig): RedisConnectionSettings =
            RedisConnectionSettings(
                url = config.redisUrl,
                password = config.redisPassword,
                tlsCaCertPem = config.redisTlsCaCertPem,
            )
    }
}
