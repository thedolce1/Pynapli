package com.pynapli.app.profilehub

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.text.input.KeyboardType
import com.pynapli.app.auth.autofillContentType
import com.pynapli.app.design.PynapliButton
import com.pynapli.app.design.PynapliButtonStyle
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliDialog
import com.pynapli.app.design.PynapliPasswordTextField
import com.pynapli.shared.auth.PasswordRules

/** Current password + new password (twice). Server errors (wrong current password) show inline. */
@Composable
internal fun ChangePasswordDialog(
    isSaving: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onSave: (current: String, new: String) -> Unit,
) {
    var current by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }

    val hint =
        when {
            new.isNotEmpty() && new.length < PasswordRules.MIN_LENGTH -> "Use at least ${PasswordRules.MIN_LENGTH} characters."
            new.isNotEmpty() && PasswordRules.isCommon(new) -> PasswordRules.TOO_COMMON_MESSAGE
            repeat.isNotEmpty() && repeat != new -> "The new passwords don't match."
            new.isNotEmpty() && new == current -> "Choose a password you aren't using now."
            else -> null
        }
    val canSave = !isSaving && current.isNotEmpty() && PasswordRules.problemWith(new) == null && repeat == new && new != current

    PynapliDialog(
        onDismiss = onDismiss,
        title = "Change password",
        body = "You'll stay signed in here. Any other phone or browser using your account will be signed out.",
        dismissible = !isSaving,
        actions = {
            PynapliButton(
                text = "Change password",
                onClick = { onSave(current, new) },
                enabled = canSave,
                isLoading = isSaving,
                modifier = Modifier.fillMaxWidth(),
            )
            PynapliButton(
                text = "Cancel",
                onClick = onDismiss,
                style = PynapliButtonStyle.Dismissive,
                enabled = !isSaving,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        // Password managers fill the current password and offer to save the new one.
        listOf(
            PasswordFieldSpec("Current password", current, ContentType.Password) { value -> current = value },
            PasswordFieldSpec("New password", new, ContentType.NewPassword) { value -> new = value },
            PasswordFieldSpec("Repeat new password", repeat, ContentType.NewPassword) { value -> repeat = value },
        ).forEach { (label, value, contentType, onChange) ->
            // One show/hide state for all three, so a member checking what they typed sees every field.
            PynapliPasswordTextField(
                value = value,
                onValueChange = onChange,
                label = label,
                enabled = !isSaving,
                passwordVisible = visible,
                onPasswordVisibleChange = { visible = it },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().autofillContentType(contentType),
            )
        }
        (hint ?: errorMessage)?.let { message ->
            Text(
                text = message,
                color = PynapliColors.Danger,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private data class PasswordFieldSpec(
    val label: String,
    val value: String,
    val contentType: ContentType,
    val onChange: (String) -> Unit,
)
