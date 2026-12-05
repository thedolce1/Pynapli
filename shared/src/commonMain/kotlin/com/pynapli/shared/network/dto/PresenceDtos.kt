package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

@Serializable
data class PresenceDeltaDto(
    val userId: String,
    val online: Boolean,
    val lastActiveAt: String,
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
