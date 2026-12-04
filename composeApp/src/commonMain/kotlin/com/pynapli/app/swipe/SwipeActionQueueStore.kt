package com.pynapli.app.swipe

import com.pynapli.shared.network.PynapliJson
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.SwipeCardDto
import com.pynapli.shared.storage.PynapliDatabase
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

interface SwipeActionQueueStore {
    suspend fun load(ownerUserId: String?): List<QueuedSwipeAction>

    suspend fun save(
        ownerUserId: String?,
        actions: List<QueuedSwipeAction>,
    )

    suspend fun clear(ownerUserId: String?)
}

object NoOpSwipeActionQueueStore : SwipeActionQueueStore {
    override suspend fun load(ownerUserId: String?): List<QueuedSwipeAction> = emptyList()

    override suspend fun save(
        ownerUserId: String?,
        actions: List<QueuedSwipeAction>,
    ) = Unit

    override suspend fun clear(ownerUserId: String?) = Unit
}

class SqlDelightSwipeActionQueueStore(
    database: PynapliDatabase,
    json: Json = PynapliJson,
) : SwipeActionQueueStore by KeyValueSwipeActionQueueStore(
        read = { key ->
            database.appMetaQueries
                .selectByKey(key)
                .executeAsOneOrNull()
                ?.value_
        },
        write = { key, value ->
            database.appMetaQueries.upsert(key = key, value_ = value, updated_at_epoch_ms = swipeQueueNowMillis())
        },
        remove = { key -> database.appMetaQueries.deleteByKey(key) },
        json = json,
    )

/**
 * The swipe queue over any string key-value store (S2-6b): SQLDelight `app_meta` on mobile,
 * `localStorage` on web, plain files on desktop. One owner-keyed JSON payload per account (the same
 * shape on every platform); a corrupted payload is deleted and reads as an empty queue, never a
 * crash. [keyFor] maps an owner to its key; the default is the mobile key, `swipe.pending.actions.v1:<owner>`.
 * Desktop passes a filename-safe one ([fileSafeSwipeQueueKey]).
 */
class KeyValueSwipeActionQueueStore(
    private val read: (key: String) -> String?,
    private val write: (key: String, value: String) -> Unit,
    private val remove: (key: String) -> Unit,
    private val json: Json = PynapliJson,
    private val keyFor: (ownerUserId: String?) -> String = ::swipeQueueKey,
) : SwipeActionQueueStore {
    override suspend fun load(ownerUserId: String?): List<QueuedSwipeAction> {
        val key = keyFor(ownerUserId)
        val value = runCatching { read(key) }.getOrNull() ?: return emptyList()
        val decoded = decodeSwipeActionQueue(value, json)
        if (decoded == null) runCatching { remove(key) }
        return decoded.orEmpty()
    }

    override suspend fun save(
        ownerUserId: String?,
        actions: List<QueuedSwipeAction>,
    ) {
        if (actions.isEmpty()) {
            clear(ownerUserId)
            return
        }
        write(keyFor(ownerUserId), encodeSwipeActionQueue(actions, json))
    }

    override suspend fun clear(ownerUserId: String?) {
        remove(keyFor(ownerUserId))
    }
}

private const val QUEUE_KEY_PREFIX = "swipe.pending.actions.v1"

private fun normalizedQueueOwner(ownerUserId: String?): String = ownerUserId?.trim()?.takeIf { it.isNotEmpty() } ?: "anonymous"

/** The mobile/web queue key for [ownerUserId]: `swipe.pending.actions.v1:<owner>` ("anonymous" when unknown). */
fun swipeQueueKey(ownerUserId: String?): String = "$QUEUE_KEY_PREFIX:${normalizedQueueOwner(ownerUserId)}"

/**
 * A queue key safe as a file name on every desktop OS (no `:`; Windows refuses it): letters, digits,
 * `.`, `-` and `_` kept, anything else becomes `_`.
 */
fun fileSafeSwipeQueueKey(ownerUserId: String?): String {
    val owner =
        buildString {
            for (char in normalizedQueueOwner(ownerUserId)) {
                append(if (char.isLetterOrDigit() || char == '-' || char == '_' || char == '.') char else '_')
            }
        }
    return "swipe-pending-actions-v1_$owner"
}

internal fun encodeSwipeActionQueue(
    actions: List<QueuedSwipeAction>,
    json: Json = PynapliJson,
): String =
    json.encodeToString(
        SwipeActionQueuePayload.serializer(),
        SwipeActionQueuePayload(actions = actions.map { it.toPersistedAction() }),
    )

/** The queued actions in [value], or null when it is not a queue payload (corrupted or foreign). */
internal fun decodeSwipeActionQueue(
    value: String,
    json: Json = PynapliJson,
): List<QueuedSwipeAction>? =
    runCatching {
        json.decodeFromString(SwipeActionQueuePayload.serializer(), value).actions.map { it.toQueuedAction() }
    }.getOrNull()

private fun QueuedSwipeAction.toPersistedAction(): PersistedQueuedSwipeAction =
    PersistedQueuedSwipeAction(
        actionId = actionId,
        deckSessionId = deckSessionId,
        card =
            PersistedSwipeCard(
                userId = card.userId,
                displayName = card.displayName,
                displayAge = card.displayAge,
                distanceLabel = card.distanceLabel,
                distanceMeters = card.distanceMeters,
                photoUrl = card.photoUrl,
                linkedPartner = card.linkedPartner,
                rankToken = card.rankToken,
            ),
        action = action,
        noteText = noteText,
        browseToken = browseToken,
    )

private fun PersistedQueuedSwipeAction.toQueuedAction(): QueuedSwipeAction =
    QueuedSwipeAction(
        actionId = actionId,
        deckSessionId = deckSessionId,
        card =
            SwipeCardDto(
                userId = card.userId,
                displayName = card.displayName,
                displayAge = card.displayAge,
                distanceLabel = card.distanceLabel,
                distanceMeters = card.distanceMeters,
                photoUrl = card.photoUrl,
                linkedPartner = card.linkedPartner,
                rankToken = card.rankToken,
            ),
        action = action,
        noteText = noteText,
        browseToken = browseToken,
    )

@OptIn(ExperimentalTime::class)
private fun swipeQueueNowMillis(): Long = Clock.System.now().toEpochMilliseconds()

@Serializable
private data class SwipeActionQueuePayload(
    val version: Int = 1,
    val actions: List<PersistedQueuedSwipeAction>,
)

@Serializable
private data class PersistedQueuedSwipeAction(
    val actionId: String,
    val deckSessionId: String?,
    val card: PersistedSwipeCard,
    val action: String,
    val noteText: String?,
    // G3-C; absent in queues written before it.
    val browseToken: String? = null,
)

@Serializable
private data class PersistedSwipeCard(
    val userId: String,
    val displayName: String,
    val displayAge: Int?,
    val distanceLabel: String?,
    val distanceMeters: Int?,
    val photoUrl: String?,
    val linkedPartner: LinkedPartnerMiniDto?,
    val rankToken: String,
)
