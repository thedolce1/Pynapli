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

/**
 * S2-6a: the Free like cap is used up. Says only that the likes refill soon (founder rule 2026-12-04: never
 * when or how long), offers the plans for unlimited likes, and "Keep browsing" (Pass and the Pineapple
 * Like stay available).
 */
@Composable
internal fun OutOfLikesSheet(
    onGetUnlimitedLikes: () -> Unit,
    onKeepBrowsing: () -> Unit,
) {
    PynapliBottomSheet(
        onDismiss = onKeepBrowsing,
        modifier = Modifier.testTag(SwipeOutOfLikesTags.SHEET),
    ) {
        PynapliSheetColumn {
            PynapliSheetTitle(text = "You're out of likes")
            Text(
                text = OUT_OF_LIKES_BODY,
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
