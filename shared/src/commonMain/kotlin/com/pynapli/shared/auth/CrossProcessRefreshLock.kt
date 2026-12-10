package com.pynapli.shared.auth

/**
 * SEC-1 review: serialises refresh-token exchanges across processes that share one [SessionStore]
 * (web tabs on one localStorage). The server revokes the whole session when a rotated refresh token
 * is presented again after its replay grace, so two tabs must never both exchange the same token.
 * [StoredSessionRefresher] takes this lock inside its per-process [SessionMutationLock] and re-reads
 * the store once it holds it, so a tab that waited sees the rotated session instead of refreshing.
 *
 * An implementation that cannot lock (no browser support) runs [block] unlocked; the refresher's
 * settle loop then remains the fallback.
 */
interface CrossProcessRefreshLock {
    suspend fun <T> withLock(block: suspend () -> T): T
}

/** Single-process stores (Android, iOS, desktop, tests): the [SessionMutationLock] is enough. */
object NoCrossProcessRefreshLock : CrossProcessRefreshLock {
    override suspend fun <T> withLock(block: suspend () -> T): T = block()
}
