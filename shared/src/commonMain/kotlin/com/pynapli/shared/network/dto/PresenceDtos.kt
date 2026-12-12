package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

/**
 * One presence answer. [known] false (SEC-5 review): the server won't say whether this member is online for
 * this viewer (beyond their reach with no tie or favorite, or not showable to them). The client keeps
 * whatever the page it fetched over HTTP said and draws nothing new; [online] is then always false and the
 * frame is identical whether the member is online or not. Older clients read it as offline.
 */
@Serializable
data class PresenceDeltaDto(
    val userId: String,
    val online: Boolean,
    val lastActiveAt: String,
    val known: Boolean = true,
)

/**
 * One presence subscription frame: the ids to watch, on one [surface] (S2-7). Each frame replaces the
 * socket's whole watch. Null [surface] is the Grid (clients before S2-7); a Swipe watch is capped at a
 * dozen ids, and each id shows live only while the Swipe deck could show that member.
 */
@Serializable
data class PresenceStreamSubscribeDto(
    val userIds: List<String>,
    val surface: String? = null,
) {
    companion object {
        const val SURFACE_GRID: String = "grid"
        const val SURFACE_SWIPE: String = "swipe"
    }
}
