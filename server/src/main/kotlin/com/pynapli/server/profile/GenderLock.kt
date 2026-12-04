package com.pynapli.server.profile

import com.pynapli.shared.profile.ProfileTaxonomies

/**
 * S2-4c gender lock (founder decision 2026-12-03; PROFILE_SETTINGS_SPEC "Gender change lock"). Kind-based
 * filters and "Who can like me" are only honest if gender cannot be flipped at will:
 *
 * - setting a gender from none is free (the sign-up Profile step, the Pick-your-gender gate);
 * - after that a member has exactly one change in the app (the profile editor);
 * - every further change through the member API is refused with GENDER_CHANGE_LOCKED;
 * - re-saving the same gender is not a change; support can always set it ([GENDER_SOURCE_SUPPORT]);
 * - an account created with an identifier of a deleted account that had a gender starts with it
 *   ([GENDER_SOURCE_RESTORED], GenderLockFingerprints), which uses the one change like an editor change;
 * - a real CHANGE (editor or support, from one of the five to another) retires the member's unanswered
 *   likes and Pineapple Likes and ends their Playing Tonight sessions (GenderChangeConsequences).
 *
 * Only support (adminSetGender) and account deletion (anonymizeProfile) may ever null or rewrite a
 * stored gender outside this rule. That matters because a stored value outside the five (NULL, or a
 * legacy `self_describe` key) reads as "none" here, and "none" makes the next member write a FREE
 * first set: any other path that cleared or corrupted a stored gender would hand the member a reset
 * lock. (The member API never clears it: an absent gender keeps the stored one, see
 * JdbcProfileMutationActions.updateProfile.) GenderLockTest pins the "none" reading.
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
internal const val GENDER_SOURCE_RESTORED = "restored"

/**
 * The sources that use the member's one in-app change: an 'editor' change, or a gender 'restored' from
 * a deleted account's fingerprint (V153). One such row means locked. The SQL twin is
 * [LOCKING_GENDER_SOURCES_SQL] (the gender_change_available column in JdbcProfileSql).
 */
internal val LOCKING_GENDER_SOURCES: Set<String> = setOf(GENDER_SOURCE_EDITOR, GENDER_SOURCE_RESTORED)

internal val LOCKING_GENDER_SOURCES_SQL: String = LOCKING_GENDER_SOURCES.joinToString { "'$it'" }

/**
 * The member write for [newGender] over the row-locked [storedGender]. A stored value outside the five
 * (a legacy `self_describe`) counts as none. A first set is labelled from [sourceHint] ("onboarding",
 * else "gate"): the label never decides anything. Throws GENDER_CHANGE_LOCKED when the one change is
 * used ([editorChanges] >= 1: the member's [LOCKING_GENDER_SOURCES] rows).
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
