package com.pynapli.web.auth

import com.pynapli.shared.auth.CrossProcessRefreshLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * SEC-1 review: one refresh at a time across every tab of the origin, through the Web Locks API
 * (`navigator.locks`). Tabs share the localStorage session; without this two tabs could both present
 * the same refresh token, and once the server's 60 s replay grace has passed a reuse revokes the
 * session. The refresher re-reads the stored session after taking the lock, so a tab that waited
 * uses the rotated token instead of refreshing again.
 *
 * Where the API is missing (very old browsers) or the request fails, the block runs unlocked and the
 * refresher's settle loop is the fallback. A wait longer than [WAIT_MILLIS] (a tab stuck holding it)
 * also falls back rather than hanging every request. The browser releases a closed tab's lock itself.
 */
internal class WebLocksRefreshLock(
    private val name: String = LOCK_NAME,
) : CrossProcessRefreshLock {
    private var nextTicket = 0

    override suspend fun <T> withLock(block: suspend () -> T): T {
        if (!webLocksAvailable()) return block()
        // Wasm runs on one thread, so a plain counter is enough to keep tickets distinct.
        val ticket = "refresh-${nextTicket++}"
        val acquired = CompletableDeferred<Boolean>()
        requestWebLock(
            name = name,
            ticket = ticket,
            // Granted after this waiter gave up (cancelled or timed out): let it go at once.
            onAcquired = { if (!acquired.complete(true)) releaseWebLock(ticket) },
            onFailed = { acquired.complete(false) },
        )
        val held =
            try {
                withTimeoutOrNull(WAIT_MILLIS) { acquired.await() }
            } catch (error: CancellationException) {
                abandon(acquired, ticket)
                throw error
            }
        if (held != true) {
            abandon(acquired, ticket)
            return block()
        }
        try {
            return block()
        } finally {
            releaseWebLock(ticket)
        }
    }

    private fun abandon(
        acquired: CompletableDeferred<Boolean>,
        ticket: String,
    ) {
        acquired.cancel()
        // No-op unless the lock was granted in the meantime.
        releaseWebLock(ticket)
    }

    private companion object {
        const val LOCK_NAME = "pynapli-session-refresh"
        const val WAIT_MILLIS = 20_000L
    }
}

// Kotlin/Wasm JS interop requires js() to be the whole body of a top-level function.

private fun webLocksAvailable(): Boolean = js("typeof navigator !== 'undefined' && !!navigator.locks && typeof navigator.locks.request === 'function'")

// Requests the exclusive lock [name]; [onAcquired] runs once it is held, and it stays held until
// releaseWebLock([ticket]). The release function is kept on the JS side, keyed by ticket.
private fun requestWebLock(
    name: String,
    ticket: String,
    onAcquired: () -> Unit,
    onFailed: () -> Unit,
): Unit =
    js(
        """
        (function() {
            var releases = window.__pynapliRefreshLockReleases = window.__pynapliRefreshLockReleases || {};
            try {
                navigator.locks.request(name, { mode: 'exclusive' }, function() {
                    return new Promise(function(resolve) {
                        releases[ticket] = resolve;
                        onAcquired();
                    });
                }).catch(function() {
                    delete releases[ticket];
                    onFailed();
                });
            } catch (e) {
                onFailed();
            }
        })()
        """,
    )

private fun releaseWebLock(ticket: String): Unit =
    js(
        """
        (function() {
            var releases = window.__pynapliRefreshLockReleases;
            var release = releases && releases[ticket];
            if (release) {
                delete releases[ticket];
                release();
            }
        })()
        """,
    )
