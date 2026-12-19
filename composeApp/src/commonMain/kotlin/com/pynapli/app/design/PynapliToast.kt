package com.pynapli.app.design

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/*
 * The app's one toast (slice UI-4, docs/DESIGN_SPEC.md "Toast"). Before this there was no
 * SnackbarHost anywhere: a passing confirmation ("Saved", "Link copied") had nowhere to go, so each
 * surface grew its own inline band or said nothing.
 *
 * - [PynapliToastEvent]: one message, with an optional action ("Undo", "View").
 * - [PynapliToastBus]: the app-wide one-off channel, a SharedFlow. One instance lives in
 *   `PynapliCommonGraph.toastBus` (manual DI) and reaches the shell as `PynapliAppGraph.toastBus`;
 *   a state holder that wants to toast takes the bus in its constructor there.
 * - [PynapliToastHost]: composed once by `PynapliApp`, above the screens and in-tree overlays and
 *   below sheets and dialogs (those are their own windows), clear of the bottom bar.
 *
 * For anything that must stay until read (an error the member has to act on), use an inline
 * `PynapliMessageBand` instead: a toast leaves on its own.
 */

/**
 * One toast. A plain class, not a data class: two toasts with the same text are still two toasts,
 * and the host animates each one in. [durationMillis] defaults to
 * [PynapliToastTokens.DURATION_MILLIS], or [PynapliToastTokens.DURATION_WITH_ACTION_MILLIS] when there
 * is an action, so there is time to reach it.
 */
@Stable
class PynapliToastEvent(
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    durationMillis: Long? = null,
) {
    val hasAction: Boolean get() = actionLabel != null && onAction != null

    val durationMillis: Long =
        durationMillis
            ?: if (hasAction) PynapliToastTokens.DURATION_WITH_ACTION_MILLIS else PynapliToastTokens.DURATION_MILLIS
}

/**
 * The app-wide toast channel. [show] never suspends: up to [BUFFER] toasts queue behind the one on
 * screen and the oldest queued one is dropped past that. Like every SharedFlow event in the app it is
 * fire-and-forget: a toast sent while no host is collecting (signed out, the onboarding stepper) is
 * not shown later.
 */
class PynapliToastBus {
    private val _events =
        MutableSharedFlow<PynapliToastEvent>(extraBufferCapacity = BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val events: SharedFlow<PynapliToastEvent> = _events.asSharedFlow()

    fun show(event: PynapliToastEvent) {
        _events.tryEmit(event)
    }

    fun show(
        message: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) = show(PynapliToastEvent(message = message, actionLabel = actionLabel, onAction = onAction))

    private companion object {
        const val BUFFER = 8
    }
}

/**
 * What the host shows: one toast at a time, each for its duration or until dismissed or acted on.
 * [show] suspends until that toast has left, so callers queue behind each other.
 */
@Stable
class PynapliToastHostState {
    var current: PynapliToastEvent? by mutableStateOf(null)
        private set

    private val mutex = Mutex()
    private var dismissed: CompletableDeferred<Unit>? = null

    suspend fun show(event: PynapliToastEvent) {
        mutex.withLock {
            val signal = CompletableDeferred<Unit>()
            dismissed = signal
            current = event
            try {
                withTimeoutOrNull(event.durationMillis) { signal.await() }
            } finally {
                current = null
                dismissed = null
            }
        }
    }

    /** Takes the current toast down now (its action was used, or it was swiped/closed). */
    fun dismiss() {
        dismissed?.complete(Unit)
    }

    /**
     * Takes [event] down if it is still the one shown, and says whether this call did it. An exiting
     * card stays tappable for its exit animation, so a second tap (or a tap that lands on the old card
     * after the next toast took over) gets false and must not run the action again.
     */
    fun dismiss(event: PynapliToastEvent): Boolean {
        if (current !== event) return false
        return dismissed?.complete(Unit) == true
    }
}

/** Collects [bus] and shows each toast in turn. The app composes this once (`PynapliApp`). */
@Composable
fun PynapliToastHost(
    bus: PynapliToastBus,
    modifier: Modifier = Modifier,
) {
    val state = remember { PynapliToastHostState() }
    LaunchedEffect(bus, state) {
        bus.events.collect { event -> state.show(event) }
    }
    PynapliToastHost(state = state, modifier = modifier)
}

/**
 * Draws [state]'s toast at the bottom centre of its bounds: a [PynapliColors.SurfaceRaised] card,
 * [PynapliShape.CardShape], 1dp [PynapliColors.Border], `bodyMedium` text and an optional
 * [PynapliButtonStyle.Text] action. It slides up and fades in, and back out; under reduced motion it
 * appears and leaves in place. Screen readers hear it as a polite live region, without losing their
 * place. The caller positions it ([modifier]: insets, the bottom bar); only the card takes touches.
 */
@Composable
fun PynapliToastHost(
    state: PynapliToastHostState,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberReducedMotion()
    val slidePx = with(LocalDensity.current) { PynapliToastTokens.SlideOffset.roundToPx() }
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        AnimatedContent(
            targetState = state.current,
            transitionSpec = {
                val enter =
                    if (reducedMotion) {
                        EnterTransition.None
                    } else {
                        slideInVertically(PynapliMotion.standardTween(PynapliMotion.STANDARD)) { slidePx } +
                            fadeIn(PynapliMotion.standardTween(PynapliMotion.STANDARD))
                    }
                val exit =
                    if (reducedMotion) {
                        ExitTransition.None
                    } else {
                        slideOutVertically(PynapliMotion.standardTween(PynapliMotion.FAST)) { slidePx } +
                            fadeOut(PynapliMotion.standardTween(PynapliMotion.FAST))
                    }
                (enter togetherWith exit).using(SizeTransform(clip = false))
            },
            contentAlignment = Alignment.BottomCenter,
            label = "pynapliToast",
        ) { event ->
            if (event != null) {
                PynapliToastCard(
                    event = event,
                    onAction = {
                        if (state.dismiss(event)) event.onAction?.invoke()
                    },
                )
            }
        }
    }
}

@Composable
private fun PynapliToastCard(
    event: PynapliToastEvent,
    onAction: () -> Unit,
) {
    Surface(
        shape = PynapliShape.CardShape,
        color = PynapliColors.SurfaceRaised,
        contentColor = PynapliColors.TextPrimary,
        border = BorderStroke(PynapliToastTokens.BorderWidth, PynapliColors.Border),
        modifier =
            Modifier
                .padding(horizontal = PynapliToastTokens.HorizontalMargin)
                .widthIn(max = PynapliToastTokens.MaxWidth)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .testTag(PynapliToastTags.TOAST),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PynapliSpacing.sm),
            modifier =
                Modifier.padding(
                    start = PynapliToastTokens.HorizontalPadding,
                    end = if (event.hasAction) PynapliSpacing.xs else PynapliToastTokens.HorizontalPadding,
                    top = PynapliToastTokens.VerticalPadding,
                    bottom = PynapliToastTokens.VerticalPadding,
                ),
        ) {
            Text(
                text = event.message,
                color = PynapliColors.TextPrimary,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f, fill = false),
            )
            val actionLabel = event.actionLabel
            if (actionLabel != null && event.onAction != null) {
                PynapliButton(
                    text = actionLabel,
                    onClick = onAction,
                    style = PynapliButtonStyle.Text,
                    size = PynapliButtonSize.Compact,
                    modifier = Modifier.testTag(PynapliToastTags.ACTION),
                )
            }
        }
    }
}

object PynapliToastTags {
    const val TOAST = "pynapli-toast"
    const val ACTION = "pynapli-toast-action"
}
