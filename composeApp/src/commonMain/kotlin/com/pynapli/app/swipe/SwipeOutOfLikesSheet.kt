package com.pynapli.app.swipe

import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.pynapli.app.design.PynapliBottomSheet
import com.pynapli.app.design.PynapliSheetActionRow
import com.pynapli.app.design.PynapliSheetColumn
import com.pynapli.app.design.PynapliSheetTitle
import com.pynapli.app.design.handCursor
import kotlinx.datetime.TimeZone

/**
 * S2-6a: the Free like cap is used up. Says when the likes refill (on the device's clock), offers the
 * plans for unlimited likes, and "Keep browsing" (Pass and the Pineapple Like stay available).
 */
@Composable
internal fun OutOfLikesSheet(
    resetAtMillis: Long?,
    nowMillis: Long,
    onGetUnlimitedLikes: () -> Unit,
    onKeepBrowsing: () -> Unit,
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
) {
    PynapliBottomSheet(
        onDismiss = onKeepBrowsing,
        modifier = Modifier.testTag(SwipeOutOfLikesTags.SHEET),
    ) {
        PynapliSheetColumn {
            PynapliSheetTitle(text = "You're out of likes")
            Text(
                text = outOfLikesRefillText(resetAtMillis = resetAtMillis, nowMillis = nowMillis, timeZone = timeZone),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag(SwipeOutOfLikesTags.BODY),
            )
            PynapliSheetActionRow {
                TextButton(
                    onClick = onKeepBrowsing,
                    modifier = Modifier.handCursor(enabled = true).testTag(SwipeOutOfLikesTags.KEEP_BROWSING),
                ) {
                    Text("Keep browsing")
                }
                Button(
                    onClick = onGetUnlimitedLikes,
                    modifier = Modifier.handCursor(enabled = true).testTag(SwipeOutOfLikesTags.GET_UNLIMITED),
                ) {
                    Text("Get unlimited likes")
                }
            }
        }
    }
}
