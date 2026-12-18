package com.pynapli.shared.profile

/**
 * Canonical gender/orientation taxonomies (PROFILE_SETTINGS_SPEC, founder decisions
 * 2026-06-10 and 2026-12-03): Grindr-style structured chips with option lists tuned for the
 * swingers lifestyle community. Profiles store the structured key.
 *
 * Gender is one of the five [genderOptions] and is required (S2-4c, 2026-12-03): there is no
 * self-describe and no "no gender" choice, because filters, Swipe and Playing Tonight all match on
 * it. A member who has not picked yet ([needsGender]) is asked to before the main app.
 *
 * Orientation keeps its free-text self-describe entry: the custom label is stored alongside the
 * [SELF_DESCRIBE] key and is excluded from structured filters.
 *
 * Shared between the Ktor server (write-path validation) and the Compose clients
 * (chip options) so the two can never drift.
 */
object ProfileTaxonomies {
    // Orientation only since S2-4c; gender has no self-describe option.
    const val SELF_DESCRIBE = "self_describe"

    data class Option(
        val key: String,
        val label: String,
    )

    val genderOptions: List<Option> =
        listOf(
            Option("man", "Man"),
            Option("woman", "Woman"),
            Option("trans_man", "Trans Man"),
            Option("trans_woman", "Trans Woman"),
            Option("non_binary", "Non-Binary"),
        )

    val orientationOptions: List<Option> =
        listOf(
            Option("straight", "Straight"),
            Option("heteroflexible", "Heteroflexible"),
            Option("bicurious", "Bicurious"),
            Option("bisexual", "Bisexual"),
            Option("pansexual", "Pansexual"),
            Option("gay", "Gay"),
            Option("lesbian", "Lesbian"),
            Option("queer", "Queer"),
            Option(SELF_DESCRIBE, "Self-describe"),
        )

    /** The five gender keys. A stored value outside this set (e.g. a legacy `self_describe`) counts as unset. */
    val genderKeys: Set<String> = genderOptions.map { it.key }.toSet()

    val orientationKeys: Set<String> = orientationOptions.map { it.key }.toSet()

    /**
     * True when a member still has to pick a gender: none stored, or a value that is no longer one
     * of the five (a legacy `self_describe`, which the V150 migration cleared but an older replica
     * could still write during a rolling deploy). Drives the onboarding Done button and the
     * existing-member "Pick your gender" gate.
     */
    fun needsGender(gender: String?): Boolean = gender == null || gender !in genderKeys

    /** Display label for a stored key (null for an unknown key). */
    fun genderLabel(key: String): String? = genderOptions.firstOrNull { it.key == key }?.label

    /** Display label for a stored key; orientation self-describe renders its custom label upstream. */
    fun orientationLabel(key: String): String? = orientationOptions.firstOrNull { it.key == key }?.label

    // Lowered from 500 (founder, 2026-12). Bios already stored over it are kept and shown in full;
    // only a new or edited bio must fit, so re-sending a stored one unchanged never blocks a save.
    const val BIO_MAX_LENGTH = 255
    const val SELF_DESCRIBE_MAX_LENGTH = 40

    // User-declared neighborhood / area label (e.g. "Mission", "Soho"). Short by design —
    // it's a one-line meta tag in the peek, not free-form text.
    const val NEIGHBORHOOD_MAX_LENGTH = 50
}
