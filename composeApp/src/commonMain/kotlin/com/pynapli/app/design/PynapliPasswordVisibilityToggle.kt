package com.pynapli.app.design

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Visibility
import com.pynapli.app.design.icons.filled.VisibilityOff

/**
 * Show/hide trailing icon for password fields, built into [PynapliPasswordTextField] (sign-in, the
 * sign-up stepper, change password, Confirm it's you) so the affordance stays consistent. Its label
 * says what a tap does ("Show password" / "Hide password"), and it carries the hand cursor.
 */
@Composable
fun PynapliPasswordVisibilityToggle(
    visible: Boolean,
    onToggle: () -> Unit,
) {
    IconButton(onClick = onToggle, modifier = Modifier.handCursor()) {
        Icon(
            imageVector = if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
            contentDescription = if (visible) "Hide password" else "Show password",
        )
    }
}
