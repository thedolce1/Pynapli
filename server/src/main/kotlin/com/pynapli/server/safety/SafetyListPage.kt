package com.pynapli.server.safety

import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * SEC-5 (#45): a keyset position in the viewer's own blocks or hidden-profiles list, ordered newest first
 * (`created_at DESC, user_id ASC`). Only the viewer's own rows, so the token carries nothing private; it is
 * still opaque to clients and parsed strictly.
 */
data class SafetyListCursor(
    val createdAt: Instant,
    val userId: UUID,
) {
    fun encode(): String =
        Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString("${createdAt.epochSecond}:${createdAt.nano}:$userId".encodeToByteArray())

    companion object {
        /** The cursor in [text], or [SafetyException] `INVALID_CURSOR`. Blank means the first page. */
        fun decodeOrNull(text: String?): SafetyListCursor? {
            if (text.isNullOrBlank()) return null
            if (text.length > MAX_CURSOR_LENGTH) throw SafetyException(INVALID_SAFETY_LIST_CURSOR)
            return runCatching {
                val parts =
                    Base64
                        .getUrlDecoder()
                        .decode(text)
                        .decodeToString()
                        .split(':')
                require(parts.size == 3)
                SafetyListCursor(
                    createdAt = Instant.ofEpochSecond(parts[0].toLong(), parts[1].toLong()),
                    userId = UUID.fromString(parts[2]),
                )
            }.getOrElse { throw SafetyException(INVALID_SAFETY_LIST_CURSOR) }
        }

        private const val MAX_CURSOR_LENGTH = 128
    }
}

/** True when a row at ([createdAt], [userId]) comes after [cursor] in newest-first order. */
internal fun SafetyListCursor?.admits(
    createdAt: Instant,
    userId: UUID,
): Boolean {
    val cursor = this ?: return true
    return createdAt < cursor.createdAt || (createdAt == cursor.createdAt && userId > cursor.userId)
}

/** The server-clamped page size for a requested [limit]. */
internal fun safetyListPageSize(limit: Int?): Int = (limit ?: DEFAULT_SAFETY_LIST_PAGE_SIZE).coerceIn(1, MAX_SAFETY_LIST_PAGE_SIZE)

const val DEFAULT_SAFETY_LIST_PAGE_SIZE = 50
const val MAX_SAFETY_LIST_PAGE_SIZE = 100
const val INVALID_SAFETY_LIST_CURSOR = "INVALID_CURSOR"
