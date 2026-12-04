package com.pynapli.app.swipe

import com.pynapli.shared.network.PynapliJson
import com.pynapli.shared.network.dto.SwipeDeckRequestDto
import com.pynapli.shared.storage.PynapliDatabase
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Remembers the viewer's solo Swipe filters across cold starts (S2-6b), on this device only, the
 * way [com.pynapli.app.grid.GridFilterStore] does for the Grid. It holds the filter choices and the
 * "Matches you / Everyone" deck mode, nothing else: no cards, no location, no cursor, no browse
 * token. Stored in the saved-preset shape (`SwipeDeckRequestDto`, minus the cursor), so unknown
 * tokens from an older build drop silently on the way back in and the server re-validates on the
 * next deck query. Psync filters are not stored here. Sign-out clears it.
 */
interface SwipeFilterStore {
    suspend fun load(): SwipeFilters?

    suspend fun save(filters: SwipeFilters)

    suspend fun clear()
}

object NoOpSwipeFilterStore : SwipeFilterStore {
    override suspend fun load(): SwipeFilters? = null

    override suspend fun save(filters: SwipeFilters) = Unit

    override suspend fun clear() = Unit
}

/** The stored filters and the account that chose them. */
@Serializable
internal data class OwnedSwipeFilters(
    val ownerUserId: String,
    val filters: SwipeDeckRequestDto,
)

internal fun encodeSwipeFilters(
    ownerUserId: String,
    filters: SwipeFilters,
    json: Json = PynapliJson,
): String =
    json.encodeToString(
        OwnedSwipeFilters.serializer(),
        // No cursor and no browse token: only the choices themselves.
        OwnedSwipeFilters(ownerUserId, filters.toSwipeDeckRequest(cursor = null).copy(browseToken = null)),
    )

/**
 * The filters stored for [ownerUserId], or null. A corrupt blob, or one chosen by another account,
 * reads as "nothing saved", never as an error.
 */
internal fun decodeSwipeFilters(
    value: String?,
    ownerUserId: String?,
    json: Json = PynapliJson,
): SwipeFilters? {
    if (value.isNullOrBlank() || ownerUserId == null) return null
    val owned = runCatching { json.decodeFromString(OwnedSwipeFilters.serializer(), value) }.getOrNull() ?: return null
    if (owned.ownerUserId != ownerUserId) return null
    return runCatching { SwipeFilters.fromSwipeDeckRequest(owned.filters) }.getOrNull()
}

/**
 * Filter choices bound to the signed-in account, like the Grid's (privacy review F9): written with
 * the account's id and restored only for that same account. Lifestyle tags are sensitive, so a
 * mismatch, no session or a corrupt blob reads as nothing saved and the blob is deleted. A save with
 * nobody signed in keeps nothing.
 */
class AccountBoundSwipeFilterStore(
    private val currentUserId: () -> String?,
    private val read: () -> String?,
    private val write: (String) -> Unit,
    private val remove: () -> Unit,
) : SwipeFilterStore {
    override suspend fun load(): SwipeFilters? {
        val value = read() ?: return null
        val restored = decodeSwipeFilters(value, currentUserId())
        if (restored == null) remove()
        return restored
    }

    override suspend fun save(filters: SwipeFilters) {
        val owner = currentUserId() ?: return remove()
        write(encodeSwipeFilters(owner, filters))
    }

    override suspend fun clear() = remove()
}

/** Android and iOS: the `app_meta` key-value table, as the Grid's filters use. */
fun sqlDelightSwipeFilterStore(
    database: PynapliDatabase,
    currentUserId: () -> String?,
): SwipeFilterStore =
    AccountBoundSwipeFilterStore(
        currentUserId = currentUserId,
        read = {
            database.appMetaQueries
                .selectByKey(SWIPE_FILTERS_KEY)
                .executeAsOneOrNull()
                ?.value_
        },
        write = { value ->
            database.appMetaQueries.upsert(key = SWIPE_FILTERS_KEY, value_ = value, updated_at_epoch_ms = swipeFilterStoreNowMillis())
        },
        remove = { database.appMetaQueries.deleteByKey(SWIPE_FILTERS_KEY) },
    )

/** The `app_meta` key on mobile; web and desktop use their own key names (WebSwipeStores, DesktopAppGraph). */
const val SWIPE_FILTERS_KEY: String = "swipe_filters_v1"

@OptIn(ExperimentalTime::class)
private fun swipeFilterStoreNowMillis(): Long = Clock.System.now().toEpochMilliseconds()
