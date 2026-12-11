package com.pynapli.app.profilehub

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliPasswordVisibilityToggle
import com.pynapli.app.design.PynapliSheetActionRow
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.handCursor

/**
 * SEC-1 step-up for Data export (requesting and downloading) and Delete account: the server wants the
 * account's email and password before it acts on a session alone. Nothing typed here is kept after the
 * sheet closes. Screen-protected (FLAG_SECURE on Android) while shown.
 *
 * [freshSignInRequired] (SEC-1 review): the account has no password and its sign-in is too old
 * (RECENT_SIGN_IN_REQUIRED). There is nothing to type, so the sheet says so and offers "Sign in again"
 * ([onSignInAgain]: sign out, back to sign-in), which never retries the action.
 */
@Composable
internal fun ConfirmItsYouSheet(
    actionLabel: String,
    isSubmitting: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConfirm: (email: String, password: String) -> Unit,
    freshSignInRequired: Boolean = false,
    onSignInAgain: () -> Unit = {},
) {
    PynapliBottomSheet(
        onDismiss = { if (!isSubmitting) onDismiss() },
        modifier = Modifier.testTag("confirm-its-you-sheet"),
        secure = true,
    ) {
        PynapliSheetColumn {
            PynapliSheetTitle(if (freshSignInRequired) "Sign in again to continue" else "Confirm it's you")
            if (freshSignInRequired) {
                SignInAgainPrompt(onCancel = onDismiss, onSignInAgain = onSignInAgain)
            } else {
                ConfirmItsYouForm(
                    actionLabel = actionLabel,
                    isSubmitting = isSubmitting,
                    errorMessage = errorMessage,
                    onCancel = onDismiss,
                    onConfirm = onConfirm,
                )
            }
        }
    }
}

/** RECENT_SIGN_IN_REQUIRED: explains the fresh sign-in and offers it. */
@Composable
private fun SignInAgainPrompt(
    onCancel: () -> Unit,
    onSignInAgain: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text =
                "For your security, this needs a recent sign-in. Sign in again with Google or Apple, " +
                    "then come back here within 10 minutes to try again.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("sign-in-again-message"),
        )
        PynapliSheetActionRow {
            TextButton(onClick = onCancel, modifier = Modifier.handCursor()) {
                Text("Cancel")
            }
            Button(
                onClick = onSignInAgain,
                modifier =
                    Modifier
                        .testTag("sign-in-again")
                        .handCursor(),
            ) {
                Text("Sign in again")
            }
        }
    }
}

/**
 * The email + password fields and their actions, also shown inline in Sign-in methods (a second
 * sheet on top of that one would stack two modals).
 */
@Composable
internal fun ConfirmItsYouForm(
    actionLabel: String,
    isSubmitting: Boolean,
    errorMessage: String?,
    onCancel: () -> Unit,
    onConfirm: (email: String, password: String) -> Unit,
) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val canConfirm = !isSubmitting && email.isNotBlank() && password.isNotEmpty()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "For your security, enter the email and password you sign in with.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = email,
            onValueChange = { email = it },
            label = { Text("Email") },
            singleLine = true,
            enabled = !isSubmitting,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            singleLine = true,
            enabled = !isSubmitting,
            visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = { PynapliPasswordVisibilityToggle(visible = visible) { visible = !visible } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        errorMessage?.let { message ->
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        PynapliSheetActionRow {
            TextButton(
                onClick = onCancel,
                enabled = !isSubmitting,
                modifier = Modifier.handCursor(enabled = !isSubmitting),
            ) {
                Text("Cancel")
            }
            Button(
                onClick = { onConfirm(email, password) },
                enabled = canConfirm,
                modifier = Modifier.handCursor(enabled = canConfirm),
            ) {
                Text(if (isSubmitting) "Checking" else actionLabel)
            }
        }
    }
}
