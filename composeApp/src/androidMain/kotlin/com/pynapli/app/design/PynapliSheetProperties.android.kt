package com.pynapli.app.design

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

private fun securePolicy(secure: Boolean): SecureFlagPolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit

@OptIn(ExperimentalMaterial3Api::class)
internal actual fun pynapliModalSheetProperties(secure: Boolean): ModalBottomSheetProperties =
    ModalBottomSheetProperties(securePolicy = securePolicy(secure))

internal actual fun pynapliWideSheetDialogProperties(secure: Boolean): DialogProperties =
    DialogProperties(securePolicy = securePolicy(secure), usePlatformDefaultWidth = false)
