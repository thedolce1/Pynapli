package com.pynapli.app.design

import androidx.compose.ui.graphics.Color

/**
 * Canonical Pynapli brand color tokens.
 *
 * Palette: "plum night" + honey gold, founder-locked 2026-12 (slice UI-1). The base ladder is a
 * plum-tinted dark (bg #150E1B, replaced the neutral near-black #0B0B0E) and the accent is honey
 * gold #F5B544 (replaced #FFC928, which read as Grindr's yellow). The text scale is the design
 * handoff's warm off-white (`Pynapli-Handoff/components/primitives.jsx`). Dark-first by design:
 * these are the product's default surface/text/accent values.
 * Feature screens and design primitives should consume these (or [PynapliSemantic]) instead of
 * hardcoding hex literals. Theme-aware widgets may still read `MaterialTheme.colorScheme`; these
 * tokens cover the brand-fixed values the Material scheme does not express.
 */
object PynapliColors {
    // Surfaces: the plum night ladder (bg #150E1B → pressed #25192E). The steps are spaced so
    // [TextTertiary] keeps ≥4.5:1 on every level (5.11 / 4.92 / 4.68 / 4.51): the pressed level is
    // the ceiling — lighten any surface past it and the dimmest meta text fails WCAG AA.
    val Black = Color(0xFF150E1B) // app background ("bg"); the name predates plum night
    val Surface = Color(0xFF1A1221)
    val SurfaceRaised = Color(0xFF201727)
    val SurfacePressed = Color(0xFF25192E)

    // Text (handoff: warm off-white scale).
    val TextPrimary = Color(0xFFF5F2EC)
    val TextSecondary = Color(0xFFA8A29A)

    // Tertiary lifted from the handoff's #6B6660 (~3.4:1 on the old #0B0B0E background, which fails
    // WCAG AA for normal text) to #8A847C (5.1:1 on plum bg, ≥4.5:1 on every surface level) — a
    // founder-approved a11y deviation from the handoff so the dimmest meta text stays legible.
    val TextTertiary = Color(0xFF8A847C)
    val TextInverse = Color(0xFF0A0A0C) // dark glyph on the honey-gold accent (10.9:1)

    // Text laid over photos (swipe card, profile hero, FOMO tiles). Slightly dimmed from
    // [TextPrimary] so it doesn't glare against bright images; one warm pair instead of the
    // per-surface near-whites (#EDEDED/#E5E5E5/#E6E1D8 …) that previously drifted apart.
    val OnPhotoPrimary = Color(0xFFEAE6DE)
    val OnPhotoSecondary = Color(0xFFCCC7BE)

    // Honey gold #F5B544 (founder-locked 2026-12, replaced #FFC928). A premium/highlight accent,
    // not a flood colour. Dark text ([TextInverse]) on it, never light.
    val Accent = Color(0xFFF5B544)
    val Success = Color(0xFF18D77A) // online dot
    val Danger = Color(0xFFFF4D5E)

    // Warning stays #FFA23A (founder decision 2026-12). Measured against honey gold: hue 31.7° vs
    // 38.3°, CIEDE2000 ΔE 8.5 (CIE76 14.2) — apart side by side, close in isolation, so pair it
    // with an icon or label rather than colour alone.
    val Warning = Color(0xFFFFA23A)

    val Info = Color(0xFF4DA3FF)

    val Border = Color(0xFF2D2236)
    val BorderSoft = Color(0xFF231A2B) // hairline dividers / sticky-bar underlines

    // Inactive track/fill for stock Material controls (slider inactive track, unchecked switch
    // track, selected filter chip, nav indicator) via the secondaryContainer and
    // surfaceContainerHighest roles. Lighter than the ladder on purpose: 1.67:1 on bg (the old
    // baseline track was 1.6:1 on the old bg), TextPrimary 10.2:1 on it. Not a text surface for
    // TextTertiary (3.1:1).
    val ControlTrack = Color(0xFF44344F)

    // Control outlines for the M3 outline roles (UI-1a review). Border/BorderSoft are hairlines and too faint
    // (1.1-1.4:1) to draw a component's edge. Outline: text-field borders, unchecked checkbox/switch,
    // 3.5:1 on bg and 3.2:1 on SurfaceRaised (WCAG 1.4.11). OutlineSubtle: OutlinedButton and FilterChip
    // borders and the auth 'or' rules, 2.3:1 on bg, close to the 2.1:1 the old baseline outlineVariant gave.
    val Outline = Color(0xFF74647E)
    val OutlineSubtle = Color(0xFF5A4A64)
    val OverlayScrim = Color(0x99090511) // plum-black backdrop scrim (60%)
    val OverlayScrimSoft = Color(0x55000000) // mid stop for photo legibility gradients
    val PhotoGradientBottom = Color(0xCC000000)
    val PhotoScrimStrong = Color(0xE6000000) // stronger bottom stop under the swipe-card footer text
    val ModalScrim = Color(0xCC090511) // full-screen dialog/overlay backdrop (e.g. the match overlay)

    // Translucent neutrals layered over photos (swipe/grid cards): chip fills/strokes, carousel
    // indicators, and the linked-partner badge fill/stroke. Named here so on-photo overlays stay
    // consistent and feature screens don't hardcode ARGB literals. On-photo *text/icons* use
    // [OnPhotoPrimary]/[OnPhotoSecondary]; these are the chrome behind them.
    val OnPhotoChipFill = Color(0x33FFFFFF)
    val OnPhotoChipStroke = Color(0x66FFFFFF)
    val OnPhotoStroke = Color(0xCCFFFFFF) // bright hairline: active carousel dot, badge ring
    val OnPhotoIndicatorInactive = Color(0x40FFFFFF)
    val OnPhotoBadgeFill = Color(0xCC1A1221) // dark plum translucent disc behind on-photo badges
    val OnPhotoHoverTint = Color(0x0FFFFFFF) // pointer hover brighten on photo tiles (web/desktop)

    // Inline banner/container tints: muted dark fills + readable borders for success/error message
    // bands (e.g. the Profile-hub message band) that must sit on the dark surface without using the
    // raw, retina-searing semantic red/green at full strength.
    val DangerContainer = Color(0xFF351317)
    val SuccessContainer = Color(0xFF172A1F)
    val SuccessBorder = Color(0xFF275C3B)

    // Linked-partner ring tones — a small categorical palette so a partner reads as a distinct
    // person on a card without competing with the brand accent. Mapped per LinkedPartnerTone
    // (GridCard); the Sun tone reuses [Accent]. Lilac replaced the old PartnerGold #C39A49 in UI-1,
    // which sat too close to honey gold and read as an accent highlight (ΔE2000 ≥23 to every
    // other partner tone, Info and Accent).
    val PartnerViolet = Color(0xFF8B5CF6)
    val PartnerLilac = Color(0xFFC7A2D9)
    val PartnerPink = Color(0xFFE85D75)
    val PartnerTeal = Color(0xFF4DB6AC)

    // Decorative dusky mauve (re-tinted from brown #4E342E for plum night): the "Visiting" travel
    // pill backdrop (Grid + Swipe) and warm avatar gradients — a quiet "context, not a tier" tone
    // rather than a loud badge color.
    val WarmBrown = Color(0xFF4A3045)

    // Plum placeholder fill/gradient for avatars and private-album tiles before media loads.
    val WarmPlaceholderDark = Color(0xFF2A2030)
    val WarmPlaceholderLight = Color(0xFF6E5866)

    // Playing Tonight privacy-first zone map: a plum near-opaque scrim behind the map error toast.
    val TonightMapScrim = Color(0xF2201727)

    // Offline presence — a warm muted grey (the dimmed counterpart to the gold accent / green online
    // dot). Replaces the cool slate/grey literals that clashed with the warm palette on the Tonight
    // map dots + halos; aliased as [PynapliSemantic.Offline].
    val Offline = Color(0xFF8A8580)

    // "Met in person" badge (members confirmed meeting them; not checked by Pynapli). A muted sage so
    // it never reads as the blue verified tick or the gold premium accent.
    val MetInPerson = Color(0xFF8FBF9F)
}

/**
 * Light-mode surface set. The dark [PynapliColors] palette is the handoff-canonical default
 * (Pynapli is dark-first); this is the secondary light variant, named here so the Material light
 * `ColorScheme` derives from tokens instead of inline literals. Brand-fixed semantics (accent,
 * online, danger…) come from [PynapliColors]/[PynapliSemantic] in both themes.
 */
object PynapliColorsLight {
    val Primary = Color(0xFF6E4B00)
    val OnPrimary = Color(0xFFFFFFFF)
    val Background = Color(0xFFF8F6F1)
    val OnBackground = Color(0xFF171510)
    val Surface = Color(0xFFFFFFFF)
    val OnSurface = Color(0xFF171510)
    val SurfaceVariant = Color(0xFFEAE4D8)
    val OnSurfaceVariant = Color(0xFF5C564D)
    val Outline = Color(0xFFD1C8B8)
    val OnError = Color(0xFFFFFFFF)
}

/**
 * Semantic aliases over [PynapliColors] so call sites express intent (online/verified/premium)
 * rather than a raw palette name. Mirrors docs/DESIGN_SPEC.md.
 */
object PynapliSemantic {
    val Online = PynapliColors.Success
    val Offline = PynapliColors.Offline
    val Verified = PynapliColors.Info
    val Premium = PynapliColors.Accent
    val Risk = PynapliColors.Warning
    val Error = PynapliColors.Danger
}
