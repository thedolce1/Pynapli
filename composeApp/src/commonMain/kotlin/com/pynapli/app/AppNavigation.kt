package com.pynapli.app

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliMotion
import com.pynapli.app.design.PynapliTabIcon
import com.pynapli.app.design.PynapliTabIcons
import com.pynapli.app.design.handCursor

internal enum class PynapliTab(
    val label: String,
    val icons: PynapliTabIcon,
) {
    Grid("Grid", PynapliTabIcons.Grid),
    Swipe("Swipe", PynapliTabIcons.Swipe),
    Activity("Activity", PynapliTabIcons.Activity),
    Messages("Messages", PynapliTabIcons.Messages),
    // No Store tab (founder decision 2026-11-17): paywalls and the profile menu open the store sheet.
}

@Composable
internal fun PynapliBottomNavigation(
    selectedTab: PynapliTab,
    unreadMessages: Int,
    activityBadgeCount: Int,
    onTabSelected: (PynapliTab) -> Unit,
    // AC-2 badges: a capped plan's Activity badge is a dot, never a number (no count of gated people).
    activityBadgeDot: Boolean = false,
) {
    NavigationBar(
        modifier = Modifier.navigationBarsPadding(),
        containerColor = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
    ) {
        PynapliTab.entries.forEach { tab ->
            val isSelected = selectedTab == tab
            NavigationBarItem(
                selected = isSelected,
                onClick = { onTabSelected(tab) },
                icon = {
                    PynapliTabIconWithBadge(
                        tab = tab,
                        isSelected = isSelected,
                        badgeCount = tab.badgeCount(unreadMessages, activityBadgeCount),
                        dotOnly = tab == PynapliTab.Activity && activityBadgeDot,
                    )
                },
                label = { Text(text = tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                colors =
                    NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.primary,
                        selectedTextColor = MaterialTheme.colorScheme.primary,
                        indicatorColor = MaterialTheme.colorScheme.surfaceVariant,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                modifier = Modifier.handCursor(),
            )
        }
    }
}

/**
 * Side navigation for Medium+ windows (WEB_PWA_GAMEPLAN.md "Window size classes"):
 * the same four tabs and badges as [PynapliBottomNavigation], stacked in a rail with
 * a hairline end divider. Compact windows keep the bottom bar untouched.
 */
@Composable
internal fun PynapliNavigationRail(
    selectedTab: PynapliTab,
    unreadMessages: Int,
    activityBadgeCount: Int,
    onTabSelected: (PynapliTab) -> Unit,
    // AC-2 badges: a capped plan's Activity badge is a dot, never a number (no count of gated people).
    activityBadgeDot: Boolean = false,
) {
    Row {
        NavigationRail(
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Spacer(modifier = Modifier.weight(1f))
            PynapliTab.entries.forEach { tab ->
                val isSelected = selectedTab == tab
                NavigationRailItem(
                    selected = isSelected,
                    onClick = { onTabSelected(tab) },
                    icon = {
                        PynapliTabIconWithBadge(
                            tab = tab,
                            isSelected = isSelected,
                            badgeCount = tab.badgeCount(unreadMessages, activityBadgeCount),
                            dotOnly = tab == PynapliTab.Activity && activityBadgeDot,
                        )
                    },
                    label = { Text(text = tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    colors =
                        NavigationRailItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.surfaceVariant,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    modifier = Modifier.handCursor(),
                )
            }
            Spacer(modifier = Modifier.weight(1f))
        }
        VerticalDivider(thickness = 1.dp, color = PynapliColors.BorderSoft)
    }
}

private fun PynapliTab.badgeCount(
    unreadMessages: Int,
    activityBadgeCount: Int,
): Int =
    when (this) {
        PynapliTab.Messages -> unreadMessages
        PynapliTab.Activity -> activityBadgeCount
        else -> 0
    }

@Composable
private fun PynapliTabIconWithBadge(
    tab: PynapliTab,
    isSelected: Boolean,
    badgeCount: Int,
    dotOnly: Boolean = false,
) {
    val iconVector = if (isSelected) tab.icons.selected else tab.icons.unselected
    if (badgeCount > 0) {
        // Pop the badge when it appears or its count increments (a dot pops only when it appears).
        val badgePop = remember { Animatable(1f) }
        LaunchedEffect(if (dotOnly) 1 else badgeCount) {
            badgePop.snapTo(1.3f)
            badgePop.animateTo(targetValue = 1f, animationSpec = PynapliMotion.popSpringFloat())
        }
        BadgedBox(
            badge = {
                val popModifier =
                    Modifier.graphicsLayer {
                        scaleX = badgePop.value
                        scaleY = badgePop.value
                    }
                // Material3 draws the small dot only when the badge has no content.
                if (dotOnly) {
                    Badge(modifier = popModifier)
                } else {
                    Badge(modifier = popModifier) {
                        Text(text = badgeCount.toBadgeText())
                    }
                }
            },
        ) {
            Icon(
                imageVector = iconVector,
                contentDescription = tab.label,
            )
        }
    } else {
        Icon(
            imageVector = iconVector,
            contentDescription = tab.label,
        )
    }
}

private fun Int.toBadgeText(): String = if (this > 9) "9+" else toString()
