package com.pynapli.app.design

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.ui.window.DialogProperties

/**
 * The window properties of a [PynapliBottomSheet] on phones. [secure] (T4c screen protection, the MC-VO
 * view-once viewer) makes the sheet's OWN window secure from its creation: Android `SecureFlagPolicy.SecureOn`
 * (FLAG_SECURE), applied by the sheet's dialog before it is first shown. Not `Inherit`: Inherit copies the flag
 * of the window the sheet is called from, which for a sheet opened inside another sheet (the view-once viewer
 * inside the overlay conversation) is that sheet's non-secure window, not the Activity's. Other platforms have
 * no such flag.
 */
@OptIn(ExperimentalMaterial3Api::class)
internal expect fun pynapliModalSheetProperties(secure: Boolean): ModalBottomSheetProperties

/** The same for the wide-window [PynapliBottomSheet] (a full-width `Dialog`); always no platform default width. */
internal expect fun pynapliWideSheetDialogProperties(secure: Boolean): DialogProperties
