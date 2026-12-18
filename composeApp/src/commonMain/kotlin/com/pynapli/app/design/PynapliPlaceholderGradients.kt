package com.pynapli.app.design

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/*
 * Canonical decorative placeholder gradients — the neutral/tinted backdrops shown behind avatars
 * and cards before a photo loads. Previously each surface (Grid tiles, Swipe deck, Activity FOMO
 * grid, Profile hero) hardcoded its own palette and some were copy-pasted across files. This is the
 * single source so the same tone/seed maps to the same color everywhere with no drift.
 *
 * Plum night (UI-1, 2026-12): every dark stop sits on the plum base ladder, and the cool Material
 * blue-greys (Slate, Graphite, Midnight) moved to dusky lavender/mauve so no tile reads grey-blue on
 * plum. Hue families are kept so the twelve tones stay distinct from each other.
 */
object PynapliPlaceholderGradients {
    /**
     * The 12 grid/avatar tone gradients. Order is load-bearing: callers index it by position
     * (the Messages new-matches rail picks fixed indexes). Do not reorder.
     */
    val cardTones: List<Brush> =
        listOf(
            Brush.linearGradient(listOf(Color(0xFF2A2030), Color(0xFF7D5B4A))), // Warm
            Brush.linearGradient(listOf(Color(0xFF221A2E), Color(0xFF6A6585))), // Slate
            Brush.linearGradient(listOf(Color(0xFF1F1622), Color(0xFFB0583F))), // Rust
            Brush.linearGradient(listOf(Color(0xFF231A28), Color(0xFF4A5A45))), // DeepGreen
            Brush.linearGradient(listOf(Color(0xFF2A2030), Color(0xFF946A45))), // Bronze
            Brush.linearGradient(listOf(Color(0xFF211827), Color(0xFF75687A))), // Graphite
            Brush.linearGradient(listOf(Color(0xFF1A1221), Color(0xFF3A5A5E))), // Teal
            Brush.linearGradient(listOf(Color(0xFF2C1F2B), Color(0xFF884C66))), // Rose
            Brush.linearGradient(listOf(Color(0xFF1D1520), Color(0xFF6E5866))), // Cocoa
            Brush.linearGradient(listOf(Color(0xFF1F1A24), Color(0xFF55694F))), // Moss
            Brush.linearGradient(listOf(Color(0xFF221A26), Color(0xFF7B6268))), // Stone
            Brush.linearGradient(listOf(Color(0xFF1C1428), Color(0xFF5A5578))), // Midnight
        )

    /** The 5 swipe-deck card gradients (distinct, warmer palette tuned for the larger card). */
    val swipeDeckTones: List<Brush> =
        listOf(
            // First stop was #B08A44 (an old-gold ochre) — moved to amber-rose so no placeholder
            // card reads as the honey-gold accent.
            Brush.linearGradient(listOf(Color(0xFF2A2030), Color(0xFFA0705A))),
            Brush.linearGradient(listOf(Color(0xFF1A1A22), Color(0xFF486C5D))),
            Brush.linearGradient(listOf(Color(0xFF251A27), Color(0xFF854D66))),
            Brush.linearGradient(listOf(Color(0xFF1C1628), Color(0xFF5E5A78))),
            Brush.linearGradient(listOf(Color(0xFF211A24), Color(0xFF725F5E))),
        )

    /** Profile hero backdrop shown behind the photo pager before/under the first image. */
    val profileHero: Brush =
        Brush.linearGradient(listOf(Color(0xFF2A2030), Color(0xFF6E5866), Color(0xFF1A1221)))

    /**
     * Messaging avatar placeholder (inbox rows + the conversation header) shown before a thread
     * photo loads. One source so the inbox and the open conversation render the same tone — these
     * two surfaces previously copy-pasted the identical indigo→green pair.
     */
    val messagingAvatar: Brush =
        Brush.linearGradient(listOf(Color(0xFF241A30), Color(0xFF1E3434)))

    /** Neutral locked/empty tile backdrop (e.g. gated Activity FOMO tiles). */
    val neutralTile: Brush =
        Brush.verticalGradient(listOf(Color(0xFF1C1423), Color(0xFF2A1F32)))

    /** Deterministic palette index from a string seed (sum of char codes), matching prior logic. */
    fun stableIndex(
        seed: String,
        size: Int,
    ): Int = seed.fold(0) { total, char -> total + char.code }.mod(size)
}
