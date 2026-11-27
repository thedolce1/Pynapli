package com.pynapli.app.boost

import androidx.compose.runtime.Immutable
import com.pynapli.shared.core.result.AppResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@Immutable
data class BoostUiState(
    val loaded: Boolean = false,
    // Boosts the viewer can spend right now (server balance, included monthly Boost counted).
    val available: Int = 0,
    // When the running Boost ends (ISO-8601); null when none is on.
    val activeEndsAt: String? = null,
    val isActivating: Boolean = false,
    val sheetVisible: Boolean = false,
    val message: String? = null,
    val errorMessage: String? = null,
    // The server said there is no Boost to spend: the sheet offers the store instead.
    val needsBoost: Boolean = false,
)

/**
 * The Grid header's Boost control (GRID_IMPLEMENTATION_SPEC "Header Boost control"). Balance,
 * activation and the inventory rules are the server's; this only shows them and asks.
 */
class BoostStateHolder(
    private val repository: BoostRepository,
) {
    private val _state = MutableStateFlow(BoostUiState())
    val state: StateFlow<BoostUiState> = _state.asStateFlow()

    suspend fun load() {
        when (val result = repository.loadStatus()) {
            is AppResult.Success ->
                _state.update {
                    it.copy(
                        loaded = true,
                        available = result.value.available,
                        activeEndsAt = result.value.activeEndsAt,
                    )
                }
            // A failed refresh keeps what is on screen; the control still opens its sheet.
            is AppResult.Failure -> _state.update { it.copy(loaded = true) }
        }
    }

    fun openSheet() {
        _state.update { it.copy(sheetVisible = true, message = null, errorMessage = null, needsBoost = false) }
    }

    fun dismissSheet() {
        _state.update { it.copy(sheetVisible = false, message = null, errorMessage = null, needsBoost = false) }
    }

    /** Spends one Boost through the server's activation (one running Boost per person, server-enforced). */
    suspend fun useBoost() {
        if (_state.value.isActivating) return
        _state.update { it.copy(isActivating = true, message = null, errorMessage = null, needsBoost = false) }
        when (val result = repository.activate()) {
            is AppResult.Success -> {
                val minutes = boostDurationMinutes(result.value.startsAt, result.value.endsAt)
                _state.update {
                    it.copy(
                        isActivating = false,
                        activeEndsAt = result.value.endsAt,
                        message =
                            when {
                                result.value.alreadyActive -> "Your Boost is already on."
                                minutes != null -> "Boost on: you're shown first to people nearby for the next $minutes minutes."
                                else -> "Boost on: you're shown first to people nearby."
                            },
                    )
                }
                load()
            }
            is AppResult.Failure ->
                _state.update {
                    if (result.error.code == BOOST_INVENTORY_REQUIRED) {
                        it.copy(
                            isActivating = false,
                            available = 0,
                            needsBoost = true,
                            errorMessage = "You don't have a Boost to use. Get one in the store.",
                        )
                    } else {
                        it.copy(isActivating = false, errorMessage = result.error.message)
                    }
                }
        }
    }

    /** The countdown reached zero: ask the server what is true now (the clock may be off). */
    suspend fun onCountdownEnded() {
        load()
    }

    /** Signed out: never show this account's Boost to the next one. */
    fun clear() {
        _state.value = BoostUiState()
    }

    internal companion object {
        const val BOOST_INVENTORY_REQUIRED = "BOOST_INVENTORY_REQUIRED"
    }
}

/** Whole seconds until [endsAt], or null when it has passed or can't be read. */
@OptIn(ExperimentalTime::class)
internal fun boostSecondsLeft(
    endsAt: String?,
    now: Instant,
): Long? {
    val end = endsAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    val seconds = (end - now).inWholeSeconds
    return seconds.takeIf { it > 0 }
}

/** "23:14" (minutes:seconds) for a running Boost's countdown. */
internal fun boostCountdownLabel(secondsLeft: Long): String {
    val safe = secondsLeft.coerceAtLeast(0)
    val minutes = safe / 60
    val seconds = (safe % 60).toString().padStart(2, '0')
    return "$minutes:$seconds"
}

/** The Boost's length in whole minutes, from the server's own window; null when it can't be read. */
@OptIn(ExperimentalTime::class)
internal fun boostDurationMinutes(
    startsAt: String,
    endsAt: String,
): Long? =
    runCatching { (Instant.parse(endsAt) - Instant.parse(startsAt)).inWholeMinutes }
        .getOrNull()
        ?.takeIf { it > 0 }
