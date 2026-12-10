package com.pynapli.server.profile

import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * SEC-1 birthdate lock (PROFILE_SETTINGS_SPEC "Birthdate"). The birthdate decides adult access and the
 * age shown on the Grid and in Swipe, so the profile editor may not move it freely:
 * - a first birthdate (none stored) is always accepted;
 * - re-sending the stored birthdate is not a change (every editor save sends it);
 * - once age verification passed, any change is refused with BIRTHDATE_LOCKED (support can still fix a
 *   wrong one);
 * - before that, one change per [BIRTHDATE_CHANGE_COOLDOWN], else BIRTHDATE_CHANGE_COOLDOWN.
 *
 * Decided by the repository on the row it holds locked, so two concurrent saves can't both use a change.
 */
internal val BIRTHDATE_CHANGE_COOLDOWN: Duration = Duration.ofDays(30)

/** True when the write is a real change, to be stamped in `profiles.birthdate_changed_at`. */
internal fun decideMemberBirthdateWrite(
    stored: LocalDate?,
    requested: LocalDate?,
    ageVerified: Boolean,
    lastChangedAt: Instant?,
    now: Instant,
): Boolean {
    if (requested == null || requested == stored) return false
    if (stored == null) return false
    if (ageVerified) throw ProfileException("BIRTHDATE_LOCKED")
    if (lastChangedAt != null && now.isBefore(lastChangedAt.plus(BIRTHDATE_CHANGE_COOLDOWN))) {
        throw ProfileException("BIRTHDATE_CHANGE_COOLDOWN")
    }
    return true
}
