package com.pynapli.app.swipe

import androidx.compose.runtime.Immutable
import com.pynapli.shared.network.dto.SwipeDealbreakerKey

@Immutable
data class SwipeFilterUi(
    val type: SwipeFilterType,
    val label: String,
    val active: Boolean,
)

enum class SwipeFilterType {
    ForYou,
    Linked,
    Age,
}

/**
 * The quick chips over the deck (S2-6b). They are toggles layered on the member's own filters, not
 * presets that replace them, and their active states are read from the filters themselves (there is
 * no stored "active chip"):
 * - Linked is on while the deck asks for linked people only.
 * - Age is on while an age range is set.
 * - For You is on while neither is.
 */
internal fun SwipeFilters.quickChips(): List<SwipeFilterUi> {
    val linkedOn = linked
    val ageOn = hasAgeRange
    return listOf(
        SwipeFilterUi(SwipeFilterType.ForYou, "For You", active = !linkedOn && !ageOn),
        SwipeFilterUi(SwipeFilterType.Linked, "Linked", active = linkedOn),
        SwipeFilterUi(SwipeFilterType.Age, "Age", active = ageOn),
    )
}

internal val SwipeFilters.hasAgeRange: Boolean get() = minimumAge != null || maximumAge != null

/** What a quick-chip tap does. */
internal sealed interface SwipeChipTap {
    /** Deal a new deck with these filters (saved as the member's filters). */
    data class Apply(
        val filters: SwipeFilters,
    ) : SwipeChipTap

    /**
     * "Age" with no age range set: the chip has no range of its own to guess (a fixed 30-55 suited
     * nobody), so the filter sheet opens on its Age section and the member picks one.
     */
    data object OpenAgeFilter : SwipeChipTap

    /** Already in the state the tap asks for (For You while no chip filter is on). */
    data object NoChange : SwipeChipTap
}

/**
 * One rule for every chip tap, so the screen and the holder agree and commonTest can pin it:
 * - Linked toggles `linked` and keeps everything else (turning it off also drops its lock).
 * - Age with a range set clears the range (and its lock); with none set it opens the sheet on Age.
 * - For You clears the chip-driven filters (Linked, Age) and keeps the rest of the custom filters.
 */
internal fun SwipeFilters.chipTap(type: SwipeFilterType): SwipeChipTap =
    when (type) {
        SwipeFilterType.Linked ->
            SwipeChipTap.Apply(
                if (linked) withoutLinkedChip() else copy(linked = true),
            )
        SwipeFilterType.Age ->
            if (hasAgeRange) SwipeChipTap.Apply(withoutAgeChip()) else SwipeChipTap.OpenAgeFilter
        SwipeFilterType.ForYou ->
            if (!linked && !hasAgeRange) SwipeChipTap.NoChange else SwipeChipTap.Apply(withoutLinkedChip().withoutAgeChip())
    }

private fun SwipeFilters.withoutLinkedChip(): SwipeFilters =
    copy(linked = false, dealbreakers = dealbreakers - SwipeDealbreakerKey.LINKED_ONLY)

private fun SwipeFilters.withoutAgeChip(): SwipeFilters =
    copy(minimumAge = null, maximumAge = null, dealbreakers = dealbreakers - SwipeDealbreakerKey.AGE)
