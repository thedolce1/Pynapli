# Pynapli Design Spec

Visual direction, navigation and token rules for the Compose Multiplatform UI (`:composeApp`, and
Compose code in `:webApp` / `:desktopApp`). Merged on 2026-11-17 from `DESIGN_AND_NAVIGATION_SPEC.md`,
`FRONTEND_DESIGN_DIRECTION_SPEC.md` and `DESIGN_TOKENS.md`; code comments that cite those names
mean this file. Wide-window layout rules live in [WEB_PWA_GAMEPLAN.md](WEB_PWA_GAMEPLAN.md).

> Pynapli should feel native, dense, private, restrained and premium: a private members' app, not a
> marketing page, a generic Material demo, or a stretched web card stack.

## Tokens: code is the source of truth

Token **values** live in code, not here:

- Colors: `design/PynapliColors.kt` (`PynapliColors`, the only palette; roles in
  `PynapliSemantic`). The Material `ColorScheme` in `PynapliTheme.kt` is **derived from** these
  objects and must not re-hardcode hexes. The scheme fills every Material role (surfaceContainer*, secondary*, tertiary*, *Container, inverse*,
  outlineVariant, scrim, transparent surfaceTint) so stock components never show Material's baseline
  lavender, and `MaterialTheme.shapes` is built from `PynapliShape`.
- Spacing, layout, widths, header, shapes, sheets, motion, grid tile and swipe card:
  `design/PynapliDimens.kt` (`PynapliSpacing`, `PynapliLayout`, `PynapliContentWidth`,
  `PynapliHeaderTokens`, `PynapliButtonTokens`, `PynapliTextFieldTokens`, `PynapliShape`, `PynapliSheetTokens`,
  `PynapliMotion`, `GridTileTokens`, `SwipeCardTokens`).
- Type: the Material `Typography` in `design/PynapliTheme.kt` is the **only** type scale (UI-2
  deleted the parallel `PynapliType` sizes). Use `MaterialTheme.typography.<role>`; a call site may
  override weight or colour, not the family.
- The marketing site mirrors the load-bearing hexes in `web/src/styles/global.css`;
  `scripts/check-web-tokens.ps1` fails when they diverge from `PynapliColors.kt`. The same script
  checks the brand copies outside Compose (PWA `index.html` theme-color, boot background, boot mark
  and retry button, `manifest.webmanifest` theme/background, the landing `Base.astro` theme-color
  and `favicon.svg`, Android `pynapli_window_background` and launcher colours) against `Black` /
  `Accent`, and fails on any pre-plum literal (the old gold `#FFC928` and its `rgba(255,201,40,…)`
  triplet, the neutral near-black ladder, the old `#1a1400` gold ink) under `web/src`, `web/public`,
  `webApp/src`, `androidApp/src/main/res`, `iosApp` and the map style. Landing CSS takes gold tints
  as `color-mix(in srgb, var(--gold) N%, transparent)` and gold-button ink as `var(--text-inverse)`.

Rules:

- **Feature code consumes tokens.** Radii and colors must be tokens, never literals. Enforced by
  `scripts/check-compose-tokens.ps1` over `composeApp/src`, `webApp/src` and `desktopApp/src`
  (excluding `design/` and test source sets): it fails on `RoundedCornerShape(<number>)`, raw
  `Color(0x…)`, and bare `Color.White/Black/...`. The escape hatch is a `token-guard:allow` comment
  on or above the line, for values that are genuinely not a palette or shape decision.
- **Pick a `PynapliShape` by the element's role:** `SmallShape` grid tiles and indicators,
  `PhotoShape` photos and thumbnails, `CardShape` cards, banners, rows and inputs, `SheetShape`
  sheets (`DialogShape` for their wide-window dialog form), `PillShape` chips.
- **Dark-only (founder 2026-12-18, like Grindr).** There is no light or system theme: App
  settings has no Theme section, `PynapliTheme` always applies the dark scheme, and a stored
  `light`/`system` value from an older build resolves to dark (`normalizedThemeMode()`). The Android
  window theme is the dark `Theme.Material` with light system-bar icons, whatever the system setting.
- **Palette is plum night + honey gold (founder-locked 2026-12, slice UI-1).** Accent is honey gold
  `PynapliColors.Accent` `#F5B544` (replaced `#FFC928`, which read as Grindr's yellow); text on it is
  the dark `TextInverse`. The base ladder is plum: bg `#150E1B` (replaced the neutral `#0B0B0E`),
  Surface `#1A1221`, SurfaceRaised `#201727`, SurfacePressed `#25192E`, BorderSoft `#231A2B`, Border
  `#2D2236`. Control tokens sit outside the text ladder: `ControlTrack` `#44344F` (inactive slider
  and switch tracks, selected filter chip, nav indicator; not a TextTertiary surface), `Outline`
  `#74647E` (stock text-field borders and the hovered `PynapliTextField` border, unchecked checkbox/switch, the `PynapliButton` Secondary border;
  3.5:1 on bg) and `OutlineSubtle` `#5A4A64` (the `outlineVariant` role: stock OutlinedButton until
  migrated, FilterChip borders; 2.3:1 on bg). SurfacePressed is the ceiling: `TextTertiary` is 4.51:1 on it, so no text surface may
  be lighter. Warning `#FFA23A` stays (CIEDE2000 ΔE 8.5 from honey, hue 32° vs 38°: pair it with an
  icon or label, not colour alone). Route every accent use
  through that token so a swap is one edit. Gold is a premium/highlight accent, never the whole UI.
  Green (`PynapliSemantic.Online`) is only for online/available signals.
- `PynapliColors.TextTertiary` is `#8A847C`, a founder-approved deviation for AA contrast. Don't
  revert it.
- **Spacing is deliberately not on a fixed scale.** Gaps are hand-tuned (8dp and 12dp dominate).
  Use `PynapliSpacing` / `PynapliLayout` where a shared rhythm applies (screen padding is
  `PynapliLayout.ScreenPadding`), hand-tune inside components, don't snap existing screens to a
  scale, and **don't** add a spacing rule to the token guard. The Grid stays denser on purpose.
- Type: **Manrope** (founder 2026-12-18, UI-2), the same face as pynapli.com, so the app and the
  site read as one brand. Four static weights ship as Compose resources in commonMain
  (`composeResources/font/manrope_regular|medium|semibold|bold.ttf`, SIL OFL 1.1, licence in
  `composeResources/files/licenses/manrope-OFL.txt`), routed through `design/PynapliTypeface.kt`
  into every `Typography` role. Use only Normal, Medium, SemiBold and Bold; Light/ExtraLight/Thin
  or ExtraBold/Black would be substituted by font matching, so don't ask for them, and there is no
  italic (don't use `FontStyle.Italic`; it would be a synthesized slant). A `style =` built from a
  bare `TextStyle(...)` replaces the theme style and drops the family: start from a typography role
  or add `MaterialTheme.typography.<role>.fontFamily`. On the web the
  shell reads the four files' bytes itself (`rememberPynapliWebFontFamily`; Compose 1.11's
  `Font(resource)` turns a failed fetch into an uncaught exception there) and provides the family to
  every `PynapliTheme`, the install pill included; a missing or non-font file gives the default face,
  never an error. It draws nothing and keeps the boot splash up (absorbing taps) until the family is
  in (3 s cap, then the fallback face), so there is no visible font swap. The service worker
  precaches the four files for offline launches. `sp` units, no
  negative letter spacing, no viewport-scaled type, compact labels on dense surfaces; large text
  only for onboarding, match and major empty states.

## Pointer, keyboard and wide windows

- Anything a pointer can activate carries `Modifier.handCursor(enabled = <its enabled>)`
  (`design/PynapliPointer.kt`). The token guard fails a clickable modifier
  (`clickable`/`combinedClickable`/`selectable`/`toggleable`) or a clickable Material control
  without it. Scrims (`indication = null`) are exempt.
- Full-screen surfaces close on Esc with `Modifier.closeOnEscape` (`design/PynapliEscape.kt`), only
  while the surface itself has focus.
- New chips and small icon buttons use `Modifier.wideChipHeight()` / `pynapliIconButtonSize(...)`
  (`design/PynapliWideControls.kt`) so they draw at 40dp on Medium+ windows; phones keep the compact
  size.

## Sheets and modals

Every modal sheet goes through `design/PynapliSheet.kt` (`PynapliBottomSheet` / `PynapliSheetScaffold`).
Never hand-roll a `ModalBottomSheet`. A short confirm or a small focused form is a dialog instead
(`PynapliDialog` / `PynapliConfirmDialog`, see "Dialogs" below); never a raw Material `AlertDialog`. On Medium+ windows the same sheet presents per
`PynapliWideSheetPresentation`: a centered dialog by default, a right-anchored side panel for the
profile peek.

**Full-screen profile on phones (Grid only).** A profile opened from the Grid uses
`PynapliBottomSheet(compactFullScreen = true)`: edge to edge, square corners, no drag handle, the
scaffold at full height; back, the close button and a downward drag still close it. A horizontal
swipe moves to the next or previous person, so photos on those pages change by tapping the left or
right third (the middle third opens the photo viewer), with the pips kept. On Medium+ windows it stays
the side panel, with Previous/Next above the profile and the Left/Right arrow keys. Swipe, Activity
and Messages keep the regular peek.

**Profile peek layout.** Photo first (`profile/ProfileDetailHero.kt`, `ProfileDetailInfo.kt`): a full-width 4:5 hero, capped at 55% of the window height, with name, age, verified, couple-verified, online or last active, and distance on the photo. Under it, in order: bio; "Into" (lifestyle Swap/Room/Other tags, in common first, ten shown then "Show all"); boundaries as one compact row; the linked partner card; and "More about me", collapsed by default (style, relationship, gender and orientation chips, experience, logistics and intent tags). The footer (Message or the Grid composer, Spark, album) stays pinned.

**Profile photo viewer.** Tapping a profile's hero photo opens `profile/ProfilePhotoViewer.kt` through
`PynapliFullScreenViewer` (design/PynapliSheet.kt): the full window on every size (not a card or side
panel), black, screen-protected like the profile. Pinch, Ctrl+wheel (trackpad pinch on the web) or a
double tap zooms 1x-4x; zoomed, a drag pans within the photo; at 1x a swipe changes photo and a
downward drag closes. Back, Esc, the close button and a downward drag at 1x close it; Left/Right change photo; "Photo n of m" with Next, Previous and Close is exposed to screen readers; reduced motion plays no animation; the hero is
left on the photo the viewer was on. Its one action, Message, does what the profile's Message does
and is hidden whenever that is hidden or off.

## Buttons

`design/PynapliButton.kt` is the app's one button (slice UI-3). Feature code uses
`PynapliButton(text, onClick, modifier, style, size, enabled, isLoading, leadingIcon)`, not Material
`Button` / `TextButton` / `OutlinedButton`; call sites outside `design/` migrate surface by surface
(UI-24 auth and onboarding, the other surface slices, UI-32 for the rest). Filter and toggle chips
are `PynapliPill` (toggle semantics: "Controls"); the provider sign-in buttons are `PynapliSocialButton` (below).
A Primary press gives a light haptic tick (UI-6).

- **One primary per surface.** Honey gold is the single most important action, nothing else. Every
  other action on the surface is Secondary, Text or Dismissive, so a gold Cancel or a gold "Manage
  photos" next to a gold Save never happens again.
- **Styles** (all colours are `PynapliColors` tokens, label in `typography.labelLarge`, `PillShape`):

  | Style | Fill | Label | Border | Use |
  |---|---|---|---|---|
  | Primary | `Accent` | `TextInverse` (10.9:1) | none | the one main action |
  | Secondary | none | `TextPrimary` | 1dp `Outline` (3.5:1 on bg) | a real alternative: Decline, Check out |
  | Text | none | `TextPrimary` | none | a low-emphasis inline action: "Send a new code" |
  | Dismissive | none | `TextSecondary` | none | Cancel, Not now, Back |
  | Destructive | `Danger` | `TextInverse` | none | irreversible actions: Block, Delete |

- **Destructive choice.** Measured from the tokens (WCAG relative luminance): `TextInverse` `#0A0A0C`
  on `Danger` `#FF4D5E` is **6.10:1**, which clears 4.5:1 for normal text, so Destructive is the
  filled red button. The alternative, `Danger` text on `DangerContainer` `#351317` with a Danger
  border, is 5.15:1 and was not needed. A filled red reads as unmistakably final, which is the job.
- **Sizes** (`PynapliButtonTokens`): Large is 48dp tall (the height of `PynapliSocialButton`) with
  20dp side padding, for full-width and stand-alone calls to action. Compact is 36dp tall with 14dp
  side padding, for rows and floating cards (a dialog's stacked actions are Large, full width). Both are minimum heights with 8dp vertical
  padding, so a wrapped or large-font label grows the pill instead of clipping on its curved edge. Compact still reserves the 48dp touch target
  (`minimumInteractiveComponentSize`), so a 36dp button is never a 36dp target.
- **Loading** (`isLoading`): a 20dp spinner with a 2dp stroke takes the label's place in a short
  cross-fade (instant under reduced motion). The label stays laid out, invisible, so the button keeps
  its width and height and nothing below it jumps (ONB-3). Clicks are ignored, the colours stay
  active (the action is running, not unavailable) and screen readers hear "Loading". Use it for every
  submitting button instead of swapping in a bare `CircularProgressIndicator`.
- **Disabled** (`enabled = false`) swaps tokens rather than fading: filled styles go to
  `SurfacePressed` with `TextTertiary` (4.51:1), Secondary keeps a hairline `Border` with a
  `TextTertiary` label, Text and Dismissive go `TextTertiary`. Clicks are ignored and the hand cursor
  is dropped.
- **Pressed, hovered, focused**: a state layer of the label colour over the fill at
  `PynapliButtonTokens` alphas (hover 8%, focus 10%, pressed 10%, the Material 3 values). Those three
  constants are the only alpha a button uses.
- **Leading icon** (`leadingIcon`): 18dp, 8dp before the label, tinted with the label colour.
- **Guard:** `scripts/check-compose-tokens.ps1` prints a warn-only list of material3 `Button`,
  `TextButton`, `OutlinedButton`, `FilledTonalButton` and `ElevatedButton` calls outside `design/`
  (total, then each file with a per-kind count). It never changes the exit code until UI-32 makes it
  a failure.

## Dialogs

`design/PynapliDialog.kt` is the one dialog shell and `design/PynapliConfirmDialog.kt` the one
confirm (slice UI-4, SYS-4). Feature code never calls Material `AlertDialog`; UI-4 migrated every
call site, and `check-compose-tokens.ps1` lists any that come back (warn-only until UI-32).

- **Shell** (`PynapliDialog(onDismiss, modifier, title, body, icon, iconTint, dismissible, scrollable, actions, content)`):
  a Material `Dialog` holding a `SurfaceRaised` card, `PynapliShape.DialogShape` (16dp, the sheet
  radius, not Material's 28dp), a 1dp `Border`, 280 to 400dp wide (`PynapliDialogTokens`), 24dp
  padding. Top to bottom: optional 28dp icon, title (`titleMedium` semibold `TextPrimary`, a
  heading for screen readers), body (`bodyMedium` `TextSecondary`), the content slot (bare `Text`
  inherits the body style), then the actions. Title and actions stay put; body and content scroll
  together when they don't fit, so content must not scroll vertically itself.
- **Actions stack full width**, the Tinder/iOS action-sheet order: the one action on top (Primary,
  or Destructive), then an optional Text-style alternative, then Cancel in the Dismissive style at
  the bottom, all `PynapliButtonSize.Large`. Never two gold actions in one dialog, never a gold
  Cancel.
- **Confirm** (`PynapliConfirmDialog(title, body, confirmLabel, onConfirm, onDismiss, destructive, isBusy, cancelLabel, secondaryLabel, onSecondary, extraContent)`):
  `destructive` makes the confirm the Destructive button (`TextInverse` on `Danger`, 6.10:1, see
  "Buttons"); `secondaryLabel` adds the middle action ("Unmatch and report"); `extraContent` sits
  under the body (Block's "Also block {partner}" tick).
- **Busy** (`isBusy`, or `dismissible = false` on the shell): the confirm shows its loading spinner
  and ignores clicks (no double confirm), the other actions are disabled, and back, Esc and an
  outside tap do nothing until the request ends.
- **Dismiss**: back (Android), Esc (web, desktop) and a tap outside call `onDismiss` when not busy.
  Esc reaches the dialog both from a focused control inside it and with nothing focused; no
  `closeOnEscape` is needed on a dialog.
- **Focus**: on Medium+ windows a confirm dialog opens with keyboard focus on the confirm, so Enter
  confirms; a destructive one starts on Cancel, so a stray Enter never blocks or deletes. A confirm
  that can't be undone but isn't red (the one-time gender change) passes `initialFocusOnCancel = true`,
  which defaults to `destructive`. Phones never move focus. Every action is reachable with Tab.
- **Copy**: a dialog never promises server behaviour the server doesn't guarantee (the log-out body
  stays "Your account stays active.").

## Menus

`design/PynapliMenu.kt` (UI-4, MSG-14): `PynapliMenu(expanded, onDismissRequest, modifier, offset, content)`
is a Material `DropdownMenu` drawn from tokens, a flat `SurfaceRaised` card with `CardShape`
corners, a 1dp `BorderSoft` border, no tonal tint and a light shadow, at least 180dp wide.
`PynapliMenuItem(text, onClick, modifier, leadingIcon, destructive, enabled)` is one row: label in
`bodyMedium` `TextPrimary`, an optional 20dp leading icon in `TextSecondary`, `TextTertiary` when
disabled, the hand cursor built in.

- **Destructive items** (Delete message, Block) draw label and icon in `Danger` (5.3:1 on
  `SurfaceRaised`). Keep it for irreversible actions so red keeps its meaning; Report, Unmatch and
  Leave chat stay neutral and confirm in a dialog.
- How a menu opens stays the caller's: a tap on an overflow button, a long-press on a message, a
  secondary (right) click on web and desktop, or the accessibility custom action. All of them just
  set `expanded`, so none of those paths changes when a menu is restyled.
- Used by the message long-press menu, the conversation overflow, the profile overflow and the
  venue row menu. Feature code never calls `DropdownMenu` / `DropdownMenuItem` directly.

## Toast

`design/PynapliToast.kt` (UI-4) is the app's one toast; there is no Material `SnackbarHost`.

- **Model and channel**: `PynapliToastEvent(message, actionLabel, onAction, durationMillis)` and
  `PynapliToastBus`, a `SharedFlow` of one-off events (`show(...)` never suspends; up to 8 queue
  behind the one on screen). One bus lives in `PynapliCommonGraph.toastBus` and reaches the shell as
  `PynapliAppGraph.toastBus`; a state holder that wants to toast takes it in its constructor there
  (manual DI). Like every SharedFlow event, a toast sent while no host is collecting (signed out,
  the onboarding stepper) is dropped.
- **Host**: `PynapliApp` composes one `PynapliToastHost`, after the shell and the in-tree overlays
  (Tonight, Psync), so a toast shows over them; sheets and dialogs are their own windows and stay
  above it. On phones it sits 12dp above the measured bottom bar (navigation-bar inset included); on
  wide windows 12dp above the system bars.
- **Look**: a `SurfaceRaised` card with `CardShape` and a 1dp `Border`, at most 480dp wide, message in
  `bodyMedium` `TextPrimary`, an optional action as a Compact Text-style `PynapliButton`.
- **Timing**: one at a time, 4 s, or 7 s when it has an action; the action fires once and takes the
  toast down.
- **Motion**: slides up 24dp and fades in (`PynapliMotion` STANDARD), slides and fades out (FAST);
  under reduced motion it appears and leaves in place.
- **Accessibility**: a polite live region, so a screen reader announces it without losing its place.
- **When**: a passing confirmation that can leave on its own ("Saved", "Link copied"). Anything the
  member must read or act on stays inline as a message band. UI-4 adds the system only; features
  move onto it in their own slices.

## Message band

`design/PynapliMessageBand.kt` (UI-4, promoted from the Profile hub's `ProfileHubMessageBand`, which
now calls it): `PynapliMessageBand(message, isError, onDismiss, modifier)`, a full-width `CardShape`
band under the thing that produced the result. Error is `DangerContainer` with a `Danger` border,
success is `SuccessContainer` with `SuccessBorder`; text is `bodyMedium` `TextPrimary`. A tap
anywhere calls `onDismiss`. Use it for results that must stay until read; use a
toast for ones that can leave on their own.

## Text fields

`design/PynapliTextField.kt` (slice UI-5, SYS-9, PROF-12) is the app's one text input; feature code
never calls Material `OutlinedTextField` / `TextField`.

- **API:** `PynapliTextField(value, onValueChange, modifier, label, placeholder, supportingText,
  errorText, isError, counter, leadingIcon, trailingIcon, enabled, readOnly, singleLine, minLines,
  maxLines, visualTransformation, keyboardOptions, keyboardActions, focusRequester, interactionSource)`
  and `PynapliPasswordTextField(...)` for passwords.
- **Look** (`PynapliTextFieldTokens`): the label sits **above** the field in `labelMedium`
  `TextSecondary` (never a floating label). The field is a filled `CardShape` box at least 48dp tall,
  `SurfaceRaised` on the background, sheets and Surface cards and `Black` inside a `PynapliDialog`
  (whose card is already `SurfaceRaised`). Its 1dp border is `Outline` idle, `TextTertiary` hovered,
  `Accent` focused and `Danger` in error; error wins over focus. Text is `bodyLarge` `TextPrimary`,
  the placeholder `TextTertiary`, the cursor `Accent`, the selection an accent tint
  (`SELECTION_ALPHA`, the only alpha a field uses).
- **Idle edge (UI-5 decision, measured):** the fill alone barely separates a field from what's behind
  it (SurfaceRaised is 1.09:1 on bg, 1.05:1 on Surface; the Black well in a dialog 1.09:1) and
  `BorderSoft` would add almost nothing (1.03-1.13:1), so the idle edge is `Outline` (3.5:1 on bg,
  3.2:1 on SurfaceRaised), meeting WCAG 1.4.11's 3:1 for the boundary that identifies the control.
  Hover brightens it to `TextTertiary` (4.7-5.1:1), focus is `Accent` (9.5:1+) and error `Danger`
  (5.3:1+). A disabled field keeps the quiet `BorderSoft` edge (inactive controls are exempt).
- **Under the field:** one `bodySmall` row. The supporting text is `TextSecondary`; in error the
  error text (or the supporting text) is `Danger` with a small error icon in front, so an error is
  never colour alone. A caller-formatted `counter` ("12/30") sits right-aligned and turns `Danger`
  in error; the state holder still owns the limit.
- **Disabled** (`enabled = false`) swaps label, text, icons and supporting text to `TextTertiary` and
  the border to `BorderSoft`, and ignores input. `readOnly` keeps the normal look and focus but
  ignores edits (the Edit profile birthdate is read-only under a tap overlay that opens the picker).
- **One node.** The label, box and supporting row are drawn in the `BasicTextField` decoration box,
  so the component is a single text-field node, exactly like the stock fields it replaced: the
  caller's `modifier` lands on it (`weight`, `fillMaxWidth`, `testTag`, `focusRequester`, key
  handlers, the autofill hint `Modifier.autofillContentType(...)`), the label merges in as the
  field's accessible name, a tap on the label focuses the field, and `isError` sets the `error()`
  semantics with the error text. The Android QA scripts find fields by their label text and the web
  QA scan by the text cursor; both are expected to keep working with the label above the box (the
  label is inside the field's bounds, and fields stay more than the scan's 8px step apart), not yet
  confirmed by a QA run.
- **Input path:** the `value: String` `BasicTextField`, the same one the stock fields used, so IME
  actions, hardware Enter, paste, autofill (Email, Password, NewPassword, SmsOtpCode, birth date
  parts) and the Wasm text input behave as before.
- **Passwords:** `PynapliPasswordTextField` masks with `PasswordVisualTransformation` (the node
  carries the password semantics), shows the show/hide toggle ("Show password" / "Hide password",
  hand cursor) and defaults to the password keyboard. Visibility is remembered per field, or hoisted
  with `passwordVisible` / `onPasswordVisibleChange` when one toggle drives several fields.
- **Not yet migrated:** the chat composer (its own pill variant in UI-18) and the Tonight, Safety and
  Venue forms (UI-22). `scripts/check-compose-tokens.ps1` prints a warn-only list of material3
  `OutlinedTextField` / `TextField` calls outside `design/`; it never changes the exit code until
  UI-32.

## Controls

`design/PynapliControls.kt` (slice UI-6, SYS-10, SYS-22) holds the app's switch, checkbox and sliders;
toggle chips are `PynapliPill` with a `selectionRole`. Feature code never calls Material `Switch`,
`Checkbox`, `RadioButton`, `Slider`, `RangeSlider` or `FilterChip`.

- **API:** `PynapliSwitch(checked, onCheckedChange, modifier, enabled, interactionSource)`,
  `PynapliCheckbox(checked, onCheckedChange, modifier, enabled, interactionSource)`,
  `PynapliCheckboxRow(label, checked, onCheckedChange, modifier, enabled)`,
  `PynapliSlider(value, onValueChange, modifier, valueRange, steps, enabled, title, valueLabel,
  onValueChangeFinished)` and `PynapliRangeSlider(...)` with the same shape; `PynapliPill` gains
  `enabled`, `selectionRole` and `hapticFeedback`. Sizes are `PynapliControlTokens`.
- **Switch:** a 52x32dp pill track, thumb 16dp off and 24dp on. Unchecked: `TextTertiary` thumb on a
  `SurfacePressed` track with a 2dp `Outline` edge; checked: `TextInverse` thumb on an `Accent` track.
  The thumb slides and grows over `PynapliMotion.FAST`, and jumps under reduced motion. With
  `onCheckedChange` it is its own `Role.Switch` toggle with a 48dp target; with `null` it only draws,
  for a row that is itself `toggleable(role = Role.Switch)` (the Profile hub privacy rows, so the
  label and the on/off state are one screen-reader stop).
- **Checkbox:** an 18dp `SmallShape` box with a 2dp `Outline` edge; checked is an `Accent` fill with a
  `TextInverse` check. `PynapliCheckboxRow` makes the label part of the one `Role.Checkbox` toggle,
  so a tap on the words ticks it; the caller's testTag lands on that node.
- **Sliders:** Material's slider underneath (step snapping, keyboard, range semantics, `SetProgress`),
  drawn as a 4dp track (`ControlTrack` inactive, `Accent` active, no tick dots) and a round 20dp
  `Accent` thumb. `steps` counts the stops between the ends, as in Material. `title` / `valueLabel`
  form the row above the track; the value stays a visible text ("Within 50 km") and is the single
  slider's screen-reader state, so TalkBack reads the step, not a percentage. The range slider's
  two thumbs keep Material's own per-thumb values.
- **Toggle chips:** `PynapliPill(selectionRole = Role.Checkbox)` for multi-select,
  `Role.RadioButton` inside a `Modifier.selectableGroup()` row for one-of. The pill is then
  `selectable`, so the selected state reaches screen readers and uiautomator. Without a role the
  pill stays a plain action (Upgrade, Filters, Turn off). `enabled = false` draws a `Border` edge and a
  `TextTertiary` label and ignores taps (the Swipe dealbreaker Lock before its filter is set).
- **States:** hover, focus and press (or drag) draw a 40dp halo behind the thumb or box at the button
  state-layer strengths (8 / 10 / 10%), the only alpha a control uses. Disabled swaps tokens:
  a `Border` edge, `ControlTrack` fills, `TextTertiary` thumb or check. Every control carries the
  hand cursor while enabled.
- **Contrast (measured from the tokens, WCAG relative luminance)** on the three surfaces controls sit
  on, `Black` (sheets) / `Surface` (Profile hub cards) / `SurfaceRaised` (dialogs):
  - unchecked switch and checkbox edge `Outline`: **3.48 / 3.36 / 3.19:1** (WCAG 1.4.11 3:1);
    the plan's `Border` (1.25 / 1.21 / 1.15:1) fails, so it is not used for an enabled edge;
  - unchecked thumb `TextTertiary` on the `SurfacePressed` track: **4.51:1**;
  - checked track, checkbox fill, slider thumb and active track `Accent`: **10.42 / 10.04 / 9.54:1**;
    `TextInverse` on `Accent` (checked thumb, check): **10.9:1**;
  - inactive slider track `ControlTrack`: **1.67 / 1.61 / 1.52:1**. No dark-ladder token reaches 3:1
    for a track without competing with the thumb, so the thumb and active track carry the
    identification and the value (`Accent` 9.5:1+, and 6.26:1 against `ControlTrack`);
  - chip labels: idle `TextSecondary` **7.47 / 7.20 / 6.84:1**, selected `Accent` on its 8% accent
    fill **9.17 / 8.71 / 8.18:1**, disabled `TextTertiary` **5.11 / 4.92 / 4.68:1**. The idle chip's
    hairline `Border` edge is not what identifies it (its text does); the selected state adds an
    `Accent` edge (10.4:1) and, on the Grid quick row, a check.
- **Haptics** (`PynapliHaptics.toggle` / `press` / `confirm`, no-ops by default, so silent on the web
  and the desktop shell): a light tick when a switch, checkbox or toggle chip changes (not on
  re-tapping the chosen one-of chip), a tick on a `PynapliButton` Primary press, and a confirm on
  message send (Spark gets the press tick: it waits on the server and can be refused). The long Grid and Swipe filter sheets' chips pass `hapticFeedback = false`;
  their dealbreaker Lock still ticks. Android follows the system touch-feedback setting (TOGGLE_ON/OFF
  from API 34, CLOCK_TICK below); iOS uses Compose's ToggleOn/Off, SegmentTick and Confirm.
- **Guard:** `scripts/check-compose-tokens.ps1` prints a warn-only list of material3 `Switch`,
  `Checkbox`, `TriStateCheckbox`, `RadioButton`, `Slider`, `RangeSlider`, `FilterChip`,
  `ElevatedFilterChip` and `InputChip` calls outside `design/`. UI-6 migrated every one, so it
  should print nothing; it never changes the exit code until UI-32.

## Sign-in provider buttons

"Continue with Google" and "Continue with Apple" (`design/PynapliSocialButtons.kt`) follow the
providers' rules, not the Pynapli palette, so their colours live in `PynapliProviderColors`, not
`PynapliColors`:

- **Titles:** only "Continue with Google" / "Continue with Apple" (both providers allow "Sign in
  with" / "Sign up with" / "Continue with"; we use one everywhere).
- **Marks are the providers' own files, never drawn in code.** Nothing lookalike is committed.
  The founder drops the official files in as Compose resources (PATH_TO_TESTERS A10):
  `composeApp/src/commonMain/composeResources/files/brand/google-g.png` and `.../apple-logo-black.png`.
  Until a file is in and its guard (`GOOGLE_MARK_IS_OFFICIAL_ARTWORK`,
  `APPLE_MARK_IS_OFFICIAL_ARTWORK`, both shipped `false`) is flipped, no button for that provider
  shows anywhere: welcome, sign-in form, or "Add" in Sign-in methods (`SocialButtonGuard`).
- **Google** (developers.google.com/identity/branding-guidelines): the dark theme on our dark
  background (fill `#131314`, 1px stroke `#8E918F`, text `#E3E3E3`); the standard colour "G" file
  at its own proportions, never recoloured or stretched (use the G as it appears in Google's
  dark-theme button asset, including its own background if it has one).
- **Apple** (HIG, "Sign in with Apple"): the white style on dark backgrounds, logo and title both
  black, no other colours; no smaller than any other sign-in button and visible without scrolling.
  The logo-only file is drawn at the button's height, uncropped.
- **Shape and size:** full width, 48dp (Apple's title 20sp, 43% of the height; Google's 14sp),
  the pill shape like every other button here; Google first,
  then Apple, then an "or" rule before Create account on the welcome landing (on the sign-in form
  the rule comes first, under Sign in).
- **Web:** the actual sign-in happens on the provider's own rendered button inside a small layer
  above the canvas (`pynapli-social.js`), styled with our tokens' hex values; it is the one modal
  that is not a `PynapliSheet`, because the provider's button must be real DOM.

## Navigation

- Bottom navigation (Compact) / navigation rail (Medium+) tabs: **Grid, Swipe, Activity, Messages**.
- **No Store tab** (founder decision 2026-11-17; the earlier "five locked tabs" rule is reversed).
  Sell from context: every paywall opens the same plans/store sheet (`store/StorePaywallSheet.kt`,
  a `PynapliBottomSheet`; a centered dialog on Medium+), scrolled to what it sells
  (`StorePaywallFocus`: plans, the Select plan, or Pineapple Likes). The profile menu's
  Subscription section has a **Plans and store** row. `/store` and store deep links open the sheet;
  browser back closes it.
- Profile and settings open from the header avatar. **Profile is never a bottom tab.**
- Header structure (`design/PynapliScreenHeader.kt`, `PynapliHeaderTokens`): left avatar, center
  context/location/search pill, right context action. Use the shared header slots; don't hand-roll
  per-surface headers.
- State is preserved per tab (Grid scroll and filters, Swipe deck, Activity tab, Messages list).
  Opening a profile, settings or detail view must not destroy the tab underneath. **Grid
  profile open/close returns to the exact same `LazyGridState` scroll position**; don't refetch or
  reorder unless the user refreshes or state expires.
- Deep links require auth where needed, are held until the user is signed in, and land on a
  neutral empty state if the target is stale or deleted.
- No tab-switch animation.

## Surfaces

| Surface | Density | Rules |
| --- | --- | --- |
| Grid | Highest | Photo fills the tile; short functional bottom gradient; name, online dot, a small verified check after the name for photo-verified people, distance, linked-partner mini icon (with a small verified check on the mini when the couple is verified: both partners photo-verified), and under the mini a tiny "34 · W" caption with the partner's own declared age and a short gender mark (M, W, TM, TW, NB; none for self-describe; `MetaTextSize` semibold `OnPhotoPrimary` on an `OnPhotoBadgeFill` pill), only where the mini shows (G2-3; never a couple label). The only other marks allowed, each a product feature: the Playing Tonight moon and a small gold "New" tag (the server's Fresh rule) top-left, the Visiting pill in the caption row, and a one-line "Active 15m ago / 1h / 3h / today / this week" caption above the name for people not online now. **No other tags or chips on tiles**; filters carry the complexity. No photo: one neutral raised surface with a person silhouette, never a colour chosen by list position. Tight gap (~1dp, `GridTileGap`). Filter changes animate items in/out/around instead of blanking the grid. Loading is incremental. |
| Grid locked tiles (Section 3) | Highest | Past the viewer's plan limit the server sends locked cards and the Grid keeps going (Grindr-style cascade: the faces are the upsell). A locked tile keeps the photo (or the silhouette), the online dot, distance and the visual badges (Tonight moon, New tag, verified check, Visiting pill); it has **no name, no active caption and no partner mini**. It takes a light dim (`Black` at 22%), **never a heavy blur**, and a small gold lock (`Accent` on the `OnPhotoBadgeFill` disc, 20dp) top-right where the partner mini would be. Screen readers hear "Locked profile, upgrade to see" and the click label "See plans"; nothing identifying. Tapping it opens the plans sheet on the plan that unlocks it, never a profile. **Boundary banner:** one full-width row inside the Grid just before the first locked tile, `CardShape` on `surfaceVariant`, a gold lock, "See everyone nearby with Social" (or Select, from the server's `unlockTier`) and a gold button naming the plan that opens the plans sheet on that plan's row. With locked cards in use the "Social unlocks more nearby profiles." row above the Grid is not shown (it stays only as the fallback when the server reports the cap without locked cards). The profile pager ends on one "See plans" page after the last person the viewer can see. |
| Swipe | Low, high focus | One person at a time, photo-first, name/age/distance, linked partner shown as context (never a couple card), one short bio line, details on expand. Physical gesture feel. No messaging unless matched (Pineapple Like with an optional note is the paid exception; Intro Notes were merged into it). |
| Playing Tonight map (T1) | Medium | Real dark MapLibre basemap, full-bleed on phones under the top floater and the draggable sheet, beside the side panel on Medium+ (the web map covers only the uncovered strip: it is a DOM layer). One marker per ~2 km zone or city, never a person: a `PillShape` pill on `SurfaceRaised` with a 1.5dp `Accent` border, up to three overlapping 24dp circular thumbnails (a gold moon when none) and "N tonight" in `labelMedium` semibold; selected fills `Accent` with `TextInverse` text. Bubbles that would overlap merge by zoom (never re-grouped by panning). The viewer is a small `TextPrimary` dot with a `Black` ring. Tapping a bubble narrows the list ("3 tonight in this area" / "in Lyon" in `Accent`, "Show all" pill); markers update in place and the camera never moves on its own. "Back to my area" is a 40dp translucent disc bottom-end on native maps; the line "Approximate areas, never exact spots" with the OSM/Protomaps credit sits bottom-start. Map/List pills top the feed header. The start sheet offers "About 2 km" / "Just my city" chips with one line saying what others see. No map configured: the abstract zone canvas. |
| Playing Tonight venue check-in (T4c) | Medium | Under the session floater, a `FloaterCard` row with a gold place icon: "Check in at a venue" (dashed border) while live, or the check-in's status ("Checked in · visible here from 22:40", "Checked in · Here now", "Waiting for your partner", "Your partner suggested a check-in") with a compact Check out / Cancel or Decline + Approve; the venue name never appears on the floater, a notice or an error chip. Three sheets, all `PynapliBottomSheet` and screen-protected (`SecureWhileShown`): the picker (filter field, `CardShape` venue rows on `SurfaceRaised` with name, kind · city · distance in `labelSmall`, a gold `PillShape` crowd chip "3+ here", an overflow menu with "Report closed", a "Suggest a venue" text button, the OSM licence line last), the confirmation (title "Check in at <venue>", the privacy paragraph in `bodyMedium`, the together and city-level lines in `bodySmall`, "About 15 min" / "About 30 min" pills, full-width primary button), and "Here now" (venue name as title, feed rows without distance, the empty state "Nobody else visible here yet.", a secondary full-width Check out). Venue kinds are always the neutral labels ("Lifestyle club", never the OSM tag). |
| Activity | Medium-high | Newest first, compact rows: avatar, action, timestamp, partner icon. Gated rows tease without feeling scammy; blur and lock states stay readable. |
| Messages | Medium | Scannable inbox, clear sent/received alignment, timestamp and state without clutter, neutral system messages. Partner invite-to-chat states are explicit; private album interactions are consent-based; safety/report actions reachable without clutter. |
| Profile peek tags | Medium | Tags the viewer also has come first in each row (lifestyle rows, then logistics and intents) and are marked "In common": the pill draws in the neutral text colour (`onSurface` border, label and an 8% fill) with a small check, so it never reads as the premium gold, the green online dot, the blue verified tick or the sage Met in person mark. Screen readers hear "In common" as the pill's state. Nothing is added: only the profile's own tags are reordered. No count banner. |
| Profile and settings | Medium-low | Calm, organized, never a marketing surface. Account, privacy, subscription, partner link, safety, albums and app management easy to find. |
| Store sheet and paywalls | Medium | Tiers understandable at a glance; linked-partner benefit prominent; add-ons clear and optional. **No fake scarcity or countdown pressure.** Same subdued visual language. |

## Motion

Motion clarifies state; it never decorates or delays. Allowed: swipe drag/spring-back/fly-out,
grid insert/remove/move, sheet open/close, match moment, partner invite and album request state
changes, a subtle Playing Tonight pulse, Activity rows entering after refresh. Not allowed: tab-switch
animation, constant decorative motion, animated backgrounds, motion that shifts layout. Respect
reduced-motion settings where the platform exposes them (`rememberReducedMotion`): Grid tiles move
with `animateItem` on a hide's backfill and a filter answer, and jump in place under reduced motion.

## Interaction and accessibility

- 48dp minimum touch targets (`PynapliLayout.MinTouchTarget`); icon buttons have stable sizes and
  content descriptions for meaningful icons.
- WCAG AA contrast. Text must not overflow buttons, cards, rows, sheets or headers at supported font
  sizes; dynamic text size must not cause overlap.
- Destructive actions require confirmation (`design/PynapliConfirmDialog.kt`, the Destructive
  confirm on top, Cancel below). Important actions get
  haptic feedback where the platform supports it (the component haptics: "Controls").
- Background refresh never moves cards or jumps the user to the top: a quiet Grid refresh updates
  presence in place and holds new people behind a "New people nearby" pill (no number). Applying a new order (the
  pill, pull-to-refresh, the wide-window Refresh button) returns to the top. No full-screen spinner
  over cached content.
- Every production screen has empty, loading, error, offline and gated states, and works with
  location and notification permissions denied.

## Do not

- Make Profile a bottom tab.
- Put tags or chips on grid tiles beyond the Tonight moon, New tag, Visiting pill and active caption
  (and the gold lock on a locked tile).
- Hardcode hex values or corner radii in feature code.
- Use negative letter spacing or viewport-scaled type.
- Use oversized radii, cards inside cards, heavy drop shadows, or generic rounded panels everywhere.
- Add decorative gradient orbs/blobs, loud gradients, neon or nightclub styling, cheesy pineapple
  overload, or flashy VIP treatment.
- Reset the Grid when a profile closes.
- Animate tab switching.

## Checklist

- [x] Tokens exist and the token guard runs in CI and every verify gate.
- [x] Grid tile follows the minimal tile rules; Swipe card follows the richer card rules.
- [x] Locked Grid tile and boundary banner (Section 3): photo kept, light dim, gold lock, no name; banner names the unlocking plan.
- [x] Activity rows support gating.
- [x] Message bubbles support consent-tap media reveal (`POST /v1/messages/{id}/reveal`) and view-once photos (MC-VO: a compact tile, never sized from the photo; the full-screen secure `PynapliSheet` viewer with a 10-second countdown opens through `POST /v1/messages/{id}/view-once/open`).
- [x] Avatar opens the profile hub; unified header system (`PynapliScreenHeader.kt`).
- [x] Every modal goes through `PynapliSheet.kt`; every dialog through `PynapliDialog` / `PynapliConfirmDialog`, every popup menu through `PynapliMenu` (UI-4). Every switch, checkbox and slider through `PynapliControls.kt`, and the Grid and Swipe filter sheets, Tonight, Safety and view-once toggle chips through `PynapliPill` with a `selectionRole` (UI-6); the remaining toggle pills (Activity tabs, Tonight map/list and intent, venue kinds, check-in delays, Psync deck size, gender and profile-edit chips) get their roles in their surface slices.
- [x] One app-wide toast (`PynapliToast.kt`) and one inline message band (`PynapliMessageBand.kt`) (UI-4).
- [ ] Partial: one text input (`PynapliTextField.kt`, UI-5) on auth, onboarding, profile hub, saved filters, Swipe, the profile composer, Travel and Hide from people you know; the chat composer (UI-18) and Tonight/Safety/Venue forms (UI-22) still use the stock field.
- [ ] Partial: per-tab state is retained in state holders; full navigation regression coverage is
  missing.
- [ ] Partial: deep-link commands are held in `AppDeepLinkStateHolder` until consumed, so they
  survive login; the stale-target empty state is not verified on every target.
- [ ] Accessibility pass for touch targets and text overflow.
- [x] Store tab replaced by the store sheet, opened from every paywall and a profile-menu row (founder decision 2026-11-17).
