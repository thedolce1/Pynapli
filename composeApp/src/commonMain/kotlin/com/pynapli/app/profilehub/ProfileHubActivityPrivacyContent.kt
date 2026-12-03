package com.pynapli.app.profilehub

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliLayout
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.VisibilityOff

@Composable
internal fun ActivityControlsContent(
    state: ProfileHubUiState,
    onBack: () -> Unit,
    onShowInViewedListsChanged: (Boolean) -> Unit,
    onAllowGridMessagesChanged: (Boolean) -> Unit,
    onGridMessagePolicyChanged: (String) -> Unit,
    onAllowFlirtsChanged: (Boolean) -> Unit,
    onAllowIntroNotesChanged: (Boolean) -> Unit,
    onAllowAlbumRequestsChanged: (Boolean) -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        ProfileHubTopBar(
            title = "Activity controls",
            onBack = onBack,
            modifier = Modifier.padding(horizontal = 16.dp),
        )

        LazyColumn(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
            contentPadding = PaddingValues(start = PynapliLayout.ScreenPadding, end = PynapliLayout.ScreenPadding, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.errorMessage?.let { message ->
                item {
                    ProfileHubMessageBand(
                        message = message,
                        isError = true,
                        onDismiss = { },
                    )
                }
            }

            item {
                ProfileHubSection("Activity visibility") {
                    PrivacyToggleRow(
                        label = "Appear in Viewed lists",
                        value = if (state.activityDraft.showInViewedLists) "Shown" else "Hidden",
                        checked = state.activityDraft.showInViewedLists,
                        onCheckedChange = onShowInViewedListsChanged,
                    )
                }
            }

            item {
                ProfileHubSection("Signals") {
                    PrivacyToggleRow(
                        label = "Allow flirts",
                        value = if (state.activityDraft.allowFlirts) "On" else "Off",
                        checked = state.activityDraft.allowFlirts,
                        onCheckedChange = onAllowFlirtsChanged,
                    )
                    PrivacyToggleRow(
                        label = "Allow notes with Pineapple Likes",
                        value = if (state.activityDraft.allowIntroNotes) "On" else "Off",
                        checked = state.activityDraft.allowIntroNotes,
                        onCheckedChange = onAllowIntroNotesChanged,
                    )
                    PrivacyToggleRow(
                        label = "Allow album requests",
                        value = if (state.activityDraft.allowAlbumRequests) "On" else "Off",
                        checked = state.activityDraft.allowAlbumRequests,
                        onCheckedChange = onAllowAlbumRequestsChanged,
                    )
                }
            }

            item {
                ProfileHubSection("Grid messages") {
                    PrivacyToggleRow(
                        label = "Allow grid messages",
                        value =
                            if (state.activityDraft.allowGridMessages) {
                                gridMessagePolicyLabel(state.activityDraft.gridMessagePolicy)
                            } else {
                                "Off"
                            },
                        checked = state.activityDraft.allowGridMessages,
                        onCheckedChange = onAllowGridMessagesChanged,
                    )
                    gridMessagePolicyOptions.forEach { option ->
                        DiscoveryStyleRow(
                            label = option.label,
                            value = option.value,
                            selected = state.activityDraft.gridMessagePolicy == option.value,
                            onSelected = onGridMessagePolicyChanged,
                        )
                    }
                }
            }
        }

        ProfileHubSaveButton(
            label = "Save controls",
            isSaving = state.isSaving,
            onSave = onSave,
        )
    }
}

@Composable
internal fun PrivacyDiscoveryContent(
    state: ProfileHubUiState,
    onBack: () -> Unit,
    onGridVisibleChanged: (Boolean) -> Unit,
    onSwipeVisibleChanged: (Boolean) -> Unit,
    onShowDistanceChanged: (Boolean) -> Unit,
    onVisibleWhileTravelingChanged: (Boolean) -> Unit,
    onSharePsyncSoloMatchesChanged: (Boolean) -> Unit,
    onSave: () -> Unit,
    onShowMetInPersonBadgeChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    // "Hide from people you know"; null hides the entry (shells that don't wire it).
    onOpenHideFromPeopleYouKnow: (() -> Unit)? = null,
    // S2-4a "Who can like me".
    onToggleLikesFrom: (String) -> Unit = {},
    onLikesFromAnyone: () -> Unit = {},
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        ProfileHubTopBar(
            title = "Privacy",
            onBack = onBack,
            modifier = Modifier.padding(horizontal = 16.dp),
        )

        LazyColumn(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
            contentPadding = PaddingValues(start = PynapliLayout.ScreenPadding, end = PynapliLayout.ScreenPadding, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.errorMessage?.let { message ->
                item {
                    ProfileHubMessageBand(
                        message = message,
                        isError = true,
                        onDismiss = { },
                    )
                }
            }

            item {
                ProfileHubSection("Discovery visibility") {
                    PrivacyToggleRow(
                        label = "Grid visibility",
                        value = if (state.privacyDraft.gridVisible) "On" else "Off",
                        checked = state.privacyDraft.gridVisible,
                        onCheckedChange = onGridVisibleChanged,
                    )
                    PrivacyToggleRow(
                        label = "Swipe visibility",
                        value = if (state.privacyDraft.swipeVisible) "On" else "Off",
                        checked = state.privacyDraft.swipeVisible,
                        onCheckedChange = onSwipeVisibleChanged,
                    )
                    // PROFILE_SETTINGS_SPEC L221-245: opting out hides the user
                    // from every discovery surface whenever their travel session
                    // is active. Off means invisible while traveling.
                    PrivacyToggleRow(
                        label = "Visible while traveling",
                        value = if (state.privacyDraft.visibleWhileTraveling) "On" else "Off",
                        checked = state.privacyDraft.visibleWhileTraveling,
                        onCheckedChange = onVisibleWhileTravelingChanged,
                    )
                    // PSYNC_SPEC: solo passthrough matches are private by default; opt in to
                    // share their count with your linked partner in the Psync recap.
                    PrivacyToggleRow(
                        label = "Share Psync solo matches",
                        value = if (state.privacyDraft.sharePsyncSoloMatches) "On" else "Off",
                        checked = state.privacyDraft.sharePsyncSoloMatches,
                        onCheckedChange = onSharePsyncSoloMatchesChanged,
                    )
                }
            }

            item {
                // S2-4a: always enforced by the server, on every plan.
                ProfileHubSection(LIKES_FROM_TITLE) {
                    MemberKindChips(
                        selected = state.privacyDraft.likesFrom,
                        onToggle = onToggleLikesFrom,
                        onAnyone = onLikesFromAnyone,
                        helper = LIKES_FROM_HELPER,
                    )
                }
            }

            item {
                ProfileHubSection("Met in person") {
                    PrivacyToggleRow(
                        label = "Show my Met in person badge",
                        value = if (state.privacyDraft.showMetInPersonBadge) "On" else "Off",
                        checked = state.privacyDraft.showMetInPersonBadge,
                        onCheckedChange = onShowMetInPersonBadgeChanged,
                    )
                    Text(
                        text = MET_IN_PERSON_SETTING_HELPER,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
            }

            item {
                ProfileHubSection("Location") {
                    PrivacyToggleRow(
                        label = "Distance display",
                        value = if (state.privacyDraft.showDistance) "Shown" else "Hidden",
                        checked = state.privacyDraft.showDistance,
                        onCheckedChange = onShowDistanceChanged,
                    )
                }
            }

            onOpenHideFromPeopleYouKnow?.let { open ->
                item {
                    ProfileHubSection("People you know") {
                        ProfileHubRow(
                            icon = Icons.Filled.VisibilityOff,
                            label = "Hide from people you know",
                            value = "Add their email so you never show up for them",
                            onClick = open,
                        )
                    }
                }
            }
        }

        ProfileHubSaveButton(
            label = "Save privacy",
            isSaving = state.isSaving,
            onSave = onSave,
        )
    }
}

/** One line under "Show my Met in person badge" (TRUST_AND_SAFETY_SPEC "Met in person"). */
internal const val MET_IN_PERSON_SETTING_HELPER =
    "When several members who've met you confirm it, a badge can show on your profile. Off until you turn it on."
