package com.pynapli.app.boost

import androidx.compose.runtime.Immutable
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.BoostReportDto
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Clock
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
    // The most recent Boost's report (counts only); null when the viewer never boosted.
    val report: BoostReportDto? = null,
    val reportSheetVisible: Boolean = false,
)

/**
 * The Grid header's Boost control (GRID_IMPLEMENTATION_SPEC "Header Boost control") and the Boost
 * report. Balance, activation, the inventory rules, the counts and "shown once" are the server's;
 * this only shows them and asks.
 */
class BoostStateHolder(
    private val repository: BoostRepository,
    private val nowMillis: () -> Long = ::boostNowMillis,
) {
    private val _state = MutableStateFlow(BoostUiState())
    val state: StateFlow<BoostUiState> = _state.asStateFlow()

    // Reports already put on screen in this run, so a failed "seen" call never re-opens one.
    private val shownReportIds = mutableSetOf<String>()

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
        refreshReport()
    }

    /**
     * Reads the latest report and, once a Boost has ended (the server says so, not the local
     * clock) and its report was never shown on any device, puts it on screen. A report for a Boost
     * that ended more than a week ago is not pushed at someone coming back after a long while.
     */
    private suspend fun refreshReport() {
        val report = (repository.latestReport() as? AppResult.Success)?.value ?: return
        val autoShow =
            !report.active &&
                !report.reportSeen &&
                report.activationId !in shownReportIds &&
                boostReportIsRecent(report.endsAt, nowMillis())
        if (autoShow) shownReportIds += report.activationId
        _state.update {
            it.copy(
                report = report,
                reportSheetVisible = it.reportSheetVisible || autoShow,
                sheetVisible = if (autoShow) false else it.sheetVisible,
            )
        }
    }

    /** "Your last Boost" from the Boost sheet: the report, refreshed (a running Boost's counts so far). */
    suspend fun openReport() {
        _state.update { it.copy(sheetVisible = false, reportSheetVisible = it.report != null) }
        val report = (repository.latestReport() as? AppResult.Success)?.value ?: return
        _state.update { it.copy(report = report, reportSheetVisible = true) }
    }

    /** Closes the report; an ended Boost's report is then marked shown, so no device offers it again. */
    suspend fun dismissReport() {
        val report = _state.value.report
        _state.update { it.copy(reportSheetVisible = false) }
        if (report == null || report.active || report.reportSeen) return
        shownReportIds += report.activationId
        val marked = (repository.markReportSeen(report.activationId) as? AppResult.Success)?.value
        _state.update { it.copy(report = marked ?: report.copy(reportSeen = true)) }
    }

    /** "Boost again" on the report: the ordinary Boost flow (use one, or get one from the store). */
    suspend fun boostAgain() {
        dismissReport()
        openSheet()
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

    /**
     * The countdown reached zero: ask the server what is true now. A device clock running ahead of the
     * server sees the Boost still running, so ask again a few times before leaving it to the next open.
     */
    suspend fun onCountdownEnded() {
        load()
        var attempts = 0
        while (_state.value.report?.active == true && attempts < COUNTDOWN_END_RETRIES) {
            delay(COUNTDOWN_END_RETRY_MILLIS)
            load()
            attempts += 1
        }
    }

    /** Signed out: never show this account's Boost to the next one. */
    fun clear() {
        shownReportIds.clear()
        _state.value = BoostUiState()
    }

    internal companion object {
        const val BOOST_INVENTORY_REQUIRED = "BOOST_INVENTORY_REQUIRED"
        const val COUNTDOWN_END_RETRIES = 5
        const val COUNTDOWN_END_RETRY_MILLIS = 3_000L
    }
}

@OptIn(ExperimentalTime::class)
internal fun boostNowMillis(): Long = Clock.System.now().toEpochMilliseconds()

/** True when the Boost ended within the last week (so its unseen report still opens by itself). */
@OptIn(ExperimentalTime::class)
internal fun boostReportIsRecent(
    endsAt: String,
    nowMillis: Long,
): Boolean =
    runCatching { nowMillis - Instant.parse(endsAt).toEpochMilliseconds() <= BOOST_REPORT_AUTO_SHOW_MILLIS }
        .getOrDefault(false)

private const val BOOST_REPORT_AUTO_SHOW_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

/** "42 views, 6 Sparks, 3 new chats": the report's one-line summary (zero counts left out). */
internal fun BoostReportDto.summaryLine(): String {
    val parts =
        listOfNotNull(
            profileViews.takeIf { it > 0 }?.let { if (it == 1) "1 view" else "$it views" },
            sparks.takeIf { it > 0 }?.let { if (it == 1) "1 Spark" else "$it Sparks" },
            likes.takeIf { it > 0 }?.let { if (it == 1) "1 like" else "$it likes" },
            newConversations.takeIf { it > 0 }?.let { if (it == 1) "1 new chat" else "$it new chats" },
        )
    return if (parts.isEmpty()) "No views, Sparks or chats this time." else parts.joinToString(", ")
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
