package com.pynapli.app.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliPill
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Lock

/** G3-C: the server's code for "reaching people in another city is Select". */
internal const val DESTINATION_SELECT_REQUIRED = "DESTINATION_SELECT_REQUIRED"

internal object DestinationSelectBannerTags {
    const val BANNER = "destination_select_banner"
    const val UPGRADE = "destination_select_upgrade"
}

/**
 * G3-C "Browse a city": browsing is free, reaching people there is Select. Shown on a profile after
 * the server refused a Spark, album request or first message with `DESTINATION_SELECT_REQUIRED`;
 * "Get Select" opens the plans. [placeLabel] is the browsed city when the viewer is browsing.
 */
@Composable
internal fun DestinationSelectBanner(
    placeLabel: String?,
    onUpgrade: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.Surface)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag(DestinationSelectBannerTags.BANNER),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Lock,
            contentDescription = null,
            tint = PynapliColors.Accent,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = destinationSelectMessage(placeLabel),
            color = PynapliColors.TextPrimary,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        PynapliPill(
            text = "Get Select",
            selected = true,
            onClick = onUpgrade,
            modifier = Modifier.testTag(DestinationSelectBannerTags.UPGRADE),
        )
    }
}

/** "Message people in Las Vegas with Select" (or "in another city" when the place is unknown). */
internal fun destinationSelectMessage(placeLabel: String?): String = "Message people in ${placeLabel ?: "another city"} with Select"
