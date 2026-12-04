package com.pynapli.server.profile

import com.pynapli.shared.profile.ProfileTaxonomies

/**
 * S2-4c gender lock (founder decision 2026-12-03; PROFILE_SETTINGS_SPEC "Gender change lock"). Kind-based
 * filters and "Who can like me" are only honest if gender cannot be flipped at will:
 *
 * - setting a gender from none is free (the sign-up Profile step, the Pick-your-gender gate);
 * - after that a member has exactly one change in the app (the profile editor);
 * - every further change through the member API is refused with GENDER_CHANGE_LOCKED;
 * - re-saving the same gender is not a change; support can always set it ([GENDER_SOURCE_SUPPORT]).
 *
 * Decided inside the profile write's transaction, on the row-locked stored gender and the member's
 * 'editor' row count, so two concurrent edits cannot both use the one change.
 */
internal sealed interface GenderWrite {
    /** Nothing to record: no gender sent, the same gender, or no gender either way. */
    data object Unchanged : GenderWrite

    data class Record(
        val fromGender: String?,
        val toGender: String,
        val source: String,
    ) : GenderWrite
}

internal const val GENDER_SOURCE_ONBOARDING = "onboarding"
internal const val GENDER_SOURCE_GATE = "gate"
internal const val GENDER_SOURCE_EDITOR = "editor"
internal const val GENDER_SOURCE_SUPPORT = "support"

/**
 * The member write for [newGender] over the row-locked [storedGender]. A stored value outside the five
 * (a legacy `self_describe`) counts as none. A first set is labelled from [sourceHint] ("onboarding",
 * else "gate"): the label never decides anything. Throws GENDER_CHANGE_LOCKED when the one change is
 * used ([editorChanges] >= 1).
 */
internal fun decideMemberGenderWrite(
    storedGender: String?,
    newGender: String?,
    editorChanges: Int,
    sourceHint: String?,
): GenderWrite {
    val from = storedGender?.takeIf { it in ProfileTaxonomies.genderKeys }
    if (newGender == null || newGender == from) return GenderWrite.Unchanged
    if (from == null) {
        val source = if (sourceHint?.trim()?.lowercase() == GENDER_SOURCE_ONBOARDING) GENDER_SOURCE_ONBOARDING else GENDER_SOURCE_GATE
        return GenderWrite.Record(fromGender = null, toGender = newGender, source = source)
    }
    if (editorChanges >= 1) throw ProfileException("GENDER_CHANGE_LOCKED")
    return GenderWrite.Record(fromGender = from, toGender = newGender, source = GENDER_SOURCE_EDITOR)
}
