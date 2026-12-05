package com.pynapli.web.settings

import com.pynapli.app.swipe.AccountBoundSwipeFilterStore
import com.pynapli.app.swipe.KeyValueSwipeActionQueueStore
import com.pynapli.app.swipe.SwipeActionQueueStore
import com.pynapli.app.swipe.SwipeFilterStore
import com.pynapli.web.platform.BrowserLocalStorage
import com.pynapli.web.platform.BrowserSessionStorage

private const val SWIPE_FILTERS_KEY = "pynapli.swipe.filters.v1"

/**
 * The solo Swipe deck's filters across browser sessions (S2-6b), in `localStorage`, exactly as the
 * Grid's ([localStorageGridFilterStore]): filter choices only, bound to [currentUserId] (every tab
 * shares `localStorage`, so another account never restores them), and sign-out clears them
 * (SwipeStateHolder.clearFiltersForSignOut).
 */
fun localStorageSwipeFilterStore(currentUserId: () -> String?): SwipeFilterStore =
    AccountBoundSwipeFilterStore(
        currentUserId = currentUserId,
        read = { BrowserLocalStorage.get(SWIPE_FILTERS_KEY) },
        write = { value -> BrowserLocalStorage.set(SWIPE_FILTERS_KEY, value) },
        remove = { BrowserLocalStorage.remove(SWIPE_FILTERS_KEY) },
    )

/**
 * The offline swipe queue on web (S2-6b): `sessionStorage`, like the Grid's card cache, so a swipe
 * made offline survives a reload and sends on reconnect, while closing the tab forgets it and nothing
 * about the swiped person (name, photo URL) lingers on a shared computer. Never `localStorage`; a
 * `localStorage` copy under the same key (none is written) is removed on every clear. Same
 * owner-keyed payload and keys as the mobile `app_meta` queue (`swipe.pending.actions.v1:<owner>`); a
 * corrupted payload is deleted and reads as an empty queue.
 */
fun sessionStorageSwipeActionQueueStore(): SwipeActionQueueStore =
    KeyValueSwipeActionQueueStore(
        read = { key -> BrowserSessionStorage.get(key) },
        write = { key, value -> BrowserSessionStorage.set(key, value) },
        remove = { key ->
            BrowserSessionStorage.remove(key)
            BrowserLocalStorage.remove(key)
        },
    )
