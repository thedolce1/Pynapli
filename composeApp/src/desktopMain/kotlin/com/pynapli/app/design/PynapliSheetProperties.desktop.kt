package com.pynapli.app.design

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.ui.window.DialogProperties

// No window flag to set here; the screen protection itself is LocalScreenSecurity's.
@OptIn(ExperimentalMaterial3Api::class)
internal actual fun pynapliModalSheetProperties(secure: Boolean): ModalBottomSheetProperties =
    ModalBottomSheetProperties(shouldDismissOnBackPress = true, shouldDismissOnClickOutside = true)

internal actual fun pynapliWideSheetDialogProperties(secure: Boolean): DialogProperties = DialogProperties(usePlatformDefaultWidth = false)
