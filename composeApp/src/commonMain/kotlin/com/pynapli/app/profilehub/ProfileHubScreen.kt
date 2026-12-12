package com.pynapli.app.profilehub

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.pynapli.app.appsettings.AppSettingsStateHolder
import com.pynapli.app.contactblocks.ContactBlocksStateHolder
import com.pynapli.app.contactblocks.HideFromPeopleYouKnowSheet
import com.pynapli.app.design.PynapliConfirmDialog
import com.pynapli.app.design.handCursor
import com.pynapli.app.media.MediaAlbumsUiState
import com.pynapli.app.messages.MessagesUiState
import com.pynapli.app.profilelink.ProfileLinksUiState
import com.pynapli.app.verification.PhotoVerificationSheet
import com.pynapli.app.verification.PhotoVerificationStateHolder
import com.pynapli.app.verification.coupleHubSummary
import com.pynapli.app.verification.hubSummary
import com.pynapli.shared.network.dto.ReauthCredentialsDto
import com.pynapli.shared.network.dto.SupportContactDto
import com.pynapli.shared.profile.ProfileTaxonomies
import kotlinx.coroutines.launch

@Composable
fun ProfileHubScreen(
    stateHolder: ProfileHubStateHolder,
    appSettingsStateHolder: AppSettingsStateHolder,
    mediaState: MediaAlbumsUiState,
    profileLinksState: ProfileLinksUiState,
    messagesState: MessagesUiState,
    viewerUserId: String?,
    profileImageUrl: String?,
    onBack: () -> Unit,
    onOpenAlbums: () -> Unit,
    onAcceptProfileLinkInvite: (String) -> Unit,
    onDeclineProfileLinkInvite: (String) -> Unit,
    onUnlinkProfileLink: () -> Unit,
    onAcceptPartnerChatInvite: (String) -> Unit,
    onDeclinePartnerChatInvite: (String) -> Unit,
    onClearProfileLinkMessages: () -> Unit,
    onClearMessagesError: () -> Unit,
    onLogout: () -> Unit,
    onOpenStore: () -> Unit = {},
    onPreviewProfile: () -> Unit = {},
    onSetDiscreetIcon: (Boolean) -> Unit = {},
    discreetIconSupported: Boolean = true,
    modifier: Modifier = Modifier,
    onStartPsync: (() -> Unit)? = null,
    photoVerificationStateHolder: PhotoVerificationStateHolder? = null,
    // RT-5 D1: "Verify as a couple" in the Partner section while linked; null hides it.
    coupleVerificationStateHolder: PhotoVerificationStateHolder? = null,
    // The platform photo picker for the selfie; null hides the action (not wired on this shell).
    onPickVerificationSelfie: (() -> Unit)? = null,
    // "Hide from people you know" (Privacy); null hides the entry.
    contactBlocksStateHolder: ContactBlocksStateHolder? = null,
    // "Share my night" in the Safety center; null hides it.
    safetyCheckInStateHolder: com.pynapli.app.safetycheckin.SafetyCheckInStateHolder? = null,
    // Settings > Sign-in methods; null (or nothing to offer) hides the row.
    signInMethodsStateHolder: SignInMethodsStateHolder? = null,
) {
    val state by stateHolder.state.collectAsState()
    var showHideFromPeopleYouKnow by remember { mutableStateOf(false) }
    val appSettingsState by appSettingsStateHolder.state.collectAsState()
    val partnerChatInvites = messagesState.partnerChatInvites(viewerUserId)
    val actionItemCount = profileLinksState.incomingInvites.size + partnerChatInvites.size
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var readyDownloadUrl by remember { mutableStateOf<String?>(null) }
    var showDeleteAccountConfirm by remember { mutableStateOf(false) }
    var deleteAccountConfirmation by remember { mutableStateOf("") }
    var showChangePassword by remember { mutableStateOf(false) }
    var showSignedInDevices by remember { mutableStateOf(false) }
    var showSignInMethods by remember { mutableStateOf(false) }
    val signInMethodsState = signInMethodsStateHolder?.state?.collectAsState()?.value
    LaunchedEffect(signInMethodsStateHolder) {
        signInMethodsStateHolder?.load()
    }

    LaunchedEffect(stateHolder) {
        stateHolder.load()
    }

    val photoVerificationState = photoVerificationStateHolder?.state?.collectAsState()?.value
    val coupleVerificationState = coupleVerificationStateHolder?.state?.collectAsState()?.value
    val currentLinkId = profileLinksState.current?.linkId
    // The couple status follows the current link: reload when it changes (relink starts unverified).
    LaunchedEffect(coupleVerificationStateHolder, currentLinkId) {
        if (currentLinkId != null) coupleVerificationStateHolder?.load()
    }
    LaunchedEffect(photoVerificationStateHolder) {
        photoVerificationStateHolder?.load()
    }

    if (state.editVisible) {
        ProfileEditContent(
            state = state,
            onBack = stateHolder::dismissEditor,
            onDisplayNameChanged = stateHolder::updateDisplayName,
            onBirthdateChanged = stateHolder::updateBirthdate,
            onBioChanged = stateHolder::updateBio,
            onNeighborhoodChanged = stateHolder::updateNeighborhood,
            onGenderChanged = stateHolder::updateGender,
            onOrientationChanged = stateHolder::updateOrientation,
            onOrientationDetailChanged = stateHolder::updateOrientationDetail,
            onRelationshipContextChanged = stateHolder::updateRelationshipContext,
            onDiscoveryStyleChanged = stateHolder::updateDiscoveryStyle,
            onToggleLifestyleTag = stateHolder::toggleLifestyleTag,
            onExperienceLevelChanged = stateHolder::updateExperienceLevel,
            onBoundaryStanceChanged = stateHolder::updateBoundaryStance,
            onToggleLogisticsTag = stateHolder::toggleLogisticsTag,
            onToggleIntent = stateHolder::toggleIntent,
            onToggleLookingFor = stateHolder::toggleLookingFor,
            onLookingForAnyone = stateHolder::clearLookingFor,
            onSave = { scope.launch { stateHolder.saveDraft() } },
            onDismissError = stateHolder::clearMessage,
            onManagePhotos = onOpenAlbums,
            profilePhotos = mediaState.profileItems,
            modifier = modifier,
            // S2-4c: the locked gender links to support: straight to the email when the contact is
            // loaded, otherwise the Safety center, which loads it and has the same entry.
            onContactSupport = {
                val contact = state.supportContact
                if (contact != null) {
                    runCatching { uriHandler.openUri(contact.toMailtoUri()) }
                } else {
                    stateHolder.openSafetyCenter()
                    scope.launch { stateHolder.loadSafetyLists() }
                }
            },
        )
        if (state.genderChangeConfirmVisible) {
            val label = ProfileTaxonomies.genderLabel(state.draft.gender) ?: state.draft.gender
            PynapliConfirmDialog(
                title = "Change your gender to $label?",
                body = "You can't change it again in the app.",
                confirmLabel = "Change",
                onConfirm = { scope.launch { stateHolder.confirmGenderChange() } },
                onDismiss = stateHolder::dismissGenderChangeConfirm,
                isBusy = state.isSaving,
            )
        }
    } else if (state.privacyVisible) {
        PrivacyDiscoveryContent(
            state = state,
            onBack = stateHolder::dismissPrivacySettings,
            onGridVisibleChanged = stateHolder::updateGridVisible,
            onSwipeVisibleChanged = stateHolder::updateSwipeVisible,
            onShowDistanceChanged = stateHolder::updateShowDistance,
            onVisibleWhileTravelingChanged = stateHolder::updateVisibleWhileTraveling,
            onSharePsyncSoloMatchesChanged = stateHolder::updateSharePsyncSoloMatches,
            onShowMetInPersonBadgeChanged = stateHolder::updateShowMetInPersonBadge,
            onToggleLikesFrom = stateHolder::toggleLikesFrom,
            onLikesFromAnyone = stateHolder::clearLikesFrom,
            onSave = { scope.launch { stateHolder.savePrivacySettings() } },
            onOpenHideFromPeopleYouKnow = contactBlocksStateHolder?.let { { showHideFromPeopleYouKnow = true } },
            modifier = modifier,
        )
        if (showHideFromPeopleYouKnow && contactBlocksStateHolder != null) {
            HideFromPeopleYouKnowSheet(
                stateHolder = contactBlocksStateHolder,
                onDismiss = { showHideFromPeopleYouKnow = false },
            )
        }
    } else if (state.partnerVisible) {
        PartnerManagementContent(
            state = state,
            profileLinksState = profileLinksState,
            onBack = stateHolder::dismissPartner,
            onAcceptInvite = onAcceptProfileLinkInvite,
            onDeclineInvite = onDeclineProfileLinkInvite,
            onUnlink = onUnlinkProfileLink,
            onPartnerVisibilityChanged = stateHolder::updatePartnerVisibility,
            onSave = { scope.launch { stateHolder.savePartner() } },
            modifier = modifier,
            onStartPsync = onStartPsync,
        )
    } else if (state.activityVisible) {
        ActivityControlsContent(
            state = state,
            onBack = stateHolder::dismissActivityControls,
            onShowInViewedListsChanged = stateHolder::updateShowInViewedLists,
            onAllowGridMessagesChanged = stateHolder::updateAllowGridMessages,
            onGridMessagePolicyChanged = stateHolder::updateGridMessagePolicy,
            onAllowFlirtsChanged = stateHolder::updateAllowFlirts,
            onAllowIntroNotesChanged = stateHolder::updateAllowIntroNotes,
            onAllowAlbumRequestsChanged = stateHolder::updateAllowAlbumRequests,
            onSave = { scope.launch { stateHolder.saveActivityControls() } },
            modifier = modifier,
        )
    } else if (state.appSettingsVisible) {
        AppSettingsContent(
            state = appSettingsState,
            onBack = stateHolder::dismissAppSettings,
            onThemeModeChanged = appSettingsStateHolder::updateThemeMode,
            onDistanceUnitChanged = appSettingsStateHolder::updateDistanceUnit,
            onDiscreetIconChanged = { enabled ->
                appSettingsStateHolder.updateDiscreetIcon(enabled)
                onSetDiscreetIcon(enabled)
            },
            onNotificationDetailChanged = appSettingsStateHolder::updateNotificationDetail,
            onMessageNotificationsChanged = appSettingsStateHolder::updateMessageNotifications,
            onMatchNotificationsChanged = appSettingsStateHolder::updateMatchNotifications,
            onActivityNotificationsChanged = appSettingsStateHolder::updateActivityNotifications,
            onFlirtNotificationsChanged = appSettingsStateHolder::updateFlirtNotifications,
            onAlbumRequestNotificationsChanged = appSettingsStateHolder::updateAlbumRequestNotifications,
            onPartnerInviteNotificationsChanged = appSettingsStateHolder::updatePartnerInviteNotifications,
            onSystemSafetyNotificationsChanged = appSettingsStateHolder::updateSystemSafetyNotifications,
            onQuietHoursEnabledChanged = appSettingsStateHolder::updateQuietHoursEnabled,
            onQuietHoursWindowChanged = appSettingsStateHolder::updateQuietHoursWindow,
            onClearError = appSettingsStateHolder::clearError,
            onSave = {
                scope.launch {
                    if (appSettingsStateHolder.saveDraft()) {
                        stateHolder.closeAppSettingsWithFeedback("App settings updated")
                    }
                }
            },
            modifier = modifier,
            discreetIconSupported = discreetIconSupported,
        )
    } else if (state.notificationCenterVisible) {
        NotificationCenterContent(
            profileLinksState = profileLinksState,
            messagesState = messagesState,
            partnerChatInvites = partnerChatInvites,
            viewerUserId = viewerUserId,
            onBack = stateHolder::dismissNotificationCenter,
            onAcceptProfileLinkInvite = onAcceptProfileLinkInvite,
            onDeclineProfileLinkInvite = onDeclineProfileLinkInvite,
            onAcceptPartnerChatInvite = onAcceptPartnerChatInvite,
            onDeclinePartnerChatInvite = onDeclinePartnerChatInvite,
            onClearProfileLinkMessages = onClearProfileLinkMessages,
            onClearMessagesError = onClearMessagesError,
            modifier = modifier,
        )
    } else if (state.safetyCenterVisible) {
        ProfileHubSafetyCenterContent(
            state = state,
            onBack = stateHolder::dismissSafetyCenter,
            onUnblockUser = { userId -> scope.launch { stateHolder.unblockUser(userId) } },
            onUnhideProfile = { userId -> scope.launch { stateHolder.unhideProfile(userId) } },
            onLoadMoreBlocks = { scope.launch { stateHolder.loadMoreBlocks() } },
            onLoadMoreHiddenProfiles = { scope.launch { stateHolder.loadMoreHiddenProfiles() } },
            onAppealRestriction = { reason -> scope.launch { stateHolder.appealRestriction(reason) } },
            onWithdrawAppeal = { appealId -> scope.launch { stateHolder.withdrawAppeal(appealId) } },
            onContactSupport = { contact -> runCatching { uriHandler.openUri(contact.toMailtoUri()) } },
            onClearMessage = stateHolder::clearMessage,
            modifier = modifier,
            safetyCheckIn = safetyCheckInStateHolder,
        )
    } else {
        ProfileHubContent(
            state = state,
            appSettingsState = appSettingsState,
            mediaState = mediaState,
            profileLinksState = profileLinksState,
            actionItemCount = actionItemCount,
            partnerChatInviteCount = partnerChatInvites.size,
            profileImageUrl = profileImageUrl,
            onBack = onBack,
            onOpenNotificationCenter = stateHolder::openNotificationCenter,
            onEditProfile = stateHolder::openEditor,
            onPreviewProfile = onPreviewProfile,
            onOpenPrivacy = stateHolder::openPrivacySettings,
            onOpenActivityControls = stateHolder::openActivityControls,
            onOpenSafetyCenter = {
                stateHolder.openSafetyCenter()
                scope.launch { stateHolder.loadSafetyLists() }
            },
            onOpenAgeVerification = stateHolder::openAgeVerification,
            photoVerificationSummary = photoVerificationState?.hubSummary(),
            onOpenPhotoVerification =
                photoVerificationStateHolder?.let { holder ->
                    {
                        holder.open()
                        scope.launch { holder.load() }
                    }
                },
            coupleVerificationSummary = coupleVerificationState?.coupleHubSummary(),
            onOpenCoupleVerification =
                coupleVerificationStateHolder?.takeIf { onPickVerificationSelfie != null }?.let { holder ->
                    {
                        holder.open()
                        scope.launch { holder.load() }
                    }
                },
            onOpenAppSettings = {
                appSettingsStateHolder.editFromCurrent()
                stateHolder.openAppSettings()
            },
            onOpenAlbums = onOpenAlbums,
            onOpenPartner = stateHolder::openPartner,
            onOpenStore = onOpenStore,
            onRequestDataExport = { scope.launch { stateHolder.onDataExportTapped()?.let { url -> readyDownloadUrl = url } } },
            onSignedInDevicesClick = {
                stateHolder.clearMessage()
                showSignedInDevices = true
                scope.launch { stateHolder.loadSignedInDevices() }
            },
            onSignInMethodsClick =
                signInMethodsStateHolder?.takeIf { signInMethodsState?.visible == true }?.let { holder ->
                    {
                        holder.clearMessages()
                        showSignInMethods = true
                        scope.launch { holder.load() }
                    }
                },
            signInMethodsSummary = signInMethodsState?.summary.orEmpty(),
            changePasswordVisible = signInMethodsState?.showChangePassword == true,
            onChangePasswordClick = {
                stateHolder.clearMessage()
                showChangePassword = true
            },
            onDeleteAccountClick = {
                deleteAccountConfirmation = ""
                showDeleteAccountConfirm = true
            },
            onLogoutClick = { showLogoutConfirm = true },
            onClearMessage = stateHolder::clearMessage,
            modifier = modifier,
        )
    }

    if (photoVerificationStateHolder != null && photoVerificationState != null && photoVerificationState.sheetVisible) {
        PhotoVerificationSheet(
            state = photoVerificationState,
            retryLabel = photoVerificationStateHolder.retryLabel(),
            onDismiss = photoVerificationStateHolder::dismiss,
            onRequestChallenge = { scope.launch { photoVerificationStateHolder.requestChallenge() } },
            onPickSelfie = onPickVerificationSelfie,
        )
    }

    if (coupleVerificationStateHolder != null && coupleVerificationState != null && coupleVerificationState.sheetVisible) {
        PhotoVerificationSheet(
            state = coupleVerificationState,
            retryLabel = coupleVerificationStateHolder.retryLabel(),
            onDismiss = coupleVerificationStateHolder::dismiss,
            onRequestChallenge = { scope.launch { coupleVerificationStateHolder.requestChallenge() } },
            onPickSelfie = onPickVerificationSelfie,
            couple = true,
        )
    }

    if (state.ageVerificationDialogVisible) {
        AgeVerificationDialog(
            state = state,
            onDismiss = stateHolder::dismissAgeVerification,
            onEditProfile = stateHolder::openEditor,
            onStart = { scope.launch { stateHolder.startAgeVerification() } },
        )
    }

    // SEC-1: the export link is fetched after a network await, which browsers no longer treat as the
    // member's tap, so a direct open can be popup-blocked. Opening it from this button is a fresh tap
    // on every platform. The link lives only in this composable, never in screen state.
    readyDownloadUrl?.let { url ->
        PynapliConfirmDialog(
            title = "Your export is ready",
            body = "The download link works for a limited time. Keep the file somewhere private.",
            confirmLabel = "Open download",
            onConfirm = {
                readyDownloadUrl = null
                runCatching { uriHandler.openUri(url) }
            },
            onDismiss = { readyDownloadUrl = null },
        )
    }

    if (showLogoutConfirm) {
        PynapliConfirmDialog(
            title = "Log out?",
            body = "Your account stays active.",
            confirmLabel = "Log out",
            onConfirm = {
                showLogoutConfirm = false
                onLogout()
            },
            onDismiss = { showLogoutConfirm = false },
        )
    }

    if (showSignedInDevices) {
        SignedInDevicesSheet(
            state = state,
            onDismiss = { showSignedInDevices = false },
            onSignOut = { sessionId -> scope.launch { stateHolder.signOutDevice(sessionId) } },
            onSignOutOthers = { scope.launch { stateHolder.signOutOtherDevices() } },
        )
    }

    if (showSignInMethods && signInMethodsStateHolder != null && signInMethodsState != null) {
        SignInMethodsSheet(
            state = signInMethodsState,
            onDismiss = { showSignInMethods = false },
            onLink = { provider -> scope.launch { signInMethodsStateHolder.link(provider) } },
            onConfirmReauth = { provider, email, password ->
                scope.launch { signInMethodsStateHolder.link(provider, ReauthCredentialsDto(email = email.trim(), password = password)) }
            },
            onDismissReauth = signInMethodsStateHolder::dismissReauth,
            onUnlink = { provider -> scope.launch { signInMethodsStateHolder.unlink(provider) } },
        )
    }

    if (showChangePassword) {
        ChangePasswordDialog(
            isSaving = state.isChangingPassword,
            errorMessage = state.errorMessage,
            onDismiss = { if (!state.isChangingPassword) showChangePassword = false },
            onSave = { current, new ->
                scope.launch {
                    if (stateHolder.changePassword(current, new)) showChangePassword = false
                }
            },
        )
    }

    if (showDeleteAccountConfirm) {
        DeleteAccountDialog(
            confirmation = deleteAccountConfirmation,
            isDeleting = state.isDeletingAccount,
            onConfirmationChanged = { deleteAccountConfirmation = it },
            onDismiss = {
                if (!state.isDeletingAccount) {
                    showDeleteAccountConfirm = false
                    deleteAccountConfirmation = ""
                }
            },
            onDelete = {
                scope.launch {
                    val deleted = stateHolder.deleteAccount(deleteAccountConfirmation)
                    // Deleted, or handed to "Confirm it's you" (which keeps the typed DELETE).
                    if (deleted || stateHolder.state.value.reauthPrompt != null) {
                        showDeleteAccountConfirm = false
                        deleteAccountConfirmation = ""
                    }
                    if (deleted) onLogout()
                }
            },
        )
    }

    state.reauthPrompt?.let { prompt ->
        val deleting = prompt.action == ReauthAction.DeleteAccount
        ConfirmItsYouSheet(
            actionLabel =
                when (prompt.action) {
                    ReauthAction.DeleteAccount -> "Delete account"
                    ReauthAction.DataExport -> "Request export"
                    ReauthAction.DataExportDownload -> "Download export"
                },
            isSubmitting = if (deleting) state.isDeletingAccount else state.isDataExportMutating,
            errorMessage = prompt.errorMessage,
            freshSignInRequired = prompt.freshSignInRequired,
            onDismiss = stateHolder::dismissReauth,
            onConfirm = { email, password ->
                scope.launch {
                    when (val outcome = stateHolder.confirmReauth(email, password)) {
                        ReauthOutcome.Deleted -> onLogout()
                        is ReauthOutcome.OpenLink -> readyDownloadUrl = outcome.url
                        ReauthOutcome.None -> Unit
                    }
                }
            },
            // SEC-1 review: signs out and returns to sign-in. Never retries the export or the deletion.
            onSignInAgain = {
                stateHolder.dismissReauth()
                onLogout()
            },
        )
    }
}

private fun SupportContactDto.toMailtoUri(): String = "mailto:$email?subject=${subject.mailtoEncode()}&body=${body.mailtoEncode()}"

private fun String.mailtoEncode(): String =
    buildString {
        for (char in this@mailtoEncode) {
            when {
                char.isLetterOrDigit() -> append(char)
                char == '-' || char == '_' || char == '.' || char == '~' -> append(char)
                char == ' ' -> append("%20")
                char == '\n' -> append("%0A")
                else -> {
                    append('%')
                    append(
                        char.code
                            .toString(16)
                            .uppercase()
                            .padStart(2, '0'),
                    )
                }
            }
        }
    }

@Composable
private fun DeleteAccountDialog(
    confirmation: String,
    isDeleting: Boolean,
    onConfirmationChanged: (String) -> Unit,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete account?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Your profile will be removed from Grid, Swipe, events, viewed lists, and active sessions. Safety and legal retention records may be preserved.",
                )
                OutlinedTextField(
                    value = confirmation,
                    onValueChange = onConfirmationChanged,
                    label = { Text("Type DELETE") },
                    singleLine = true,
                    enabled = !isDeleting,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onDelete,
                enabled = !isDeleting && confirmation.trim() == "DELETE",
                modifier = Modifier.handCursor(enabled = !isDeleting && confirmation.trim() == "DELETE"),
            ) {
                Text(if (isDeleting) "Deleting" else "Delete")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isDeleting,
                modifier = Modifier.handCursor(enabled = !isDeleting),
            ) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun AgeVerificationDialog(
    state: ProfileHubUiState,
    onDismiss: () -> Unit,
    onEditProfile: () -> Unit,
    onStart: () -> Unit,
) {
    val profile = state.me?.profile
    val status = state.ageVerificationStatus?.status
    val hasBirthdate = !profile?.birthdate.isNullOrBlank()
    val alreadyVerified = profile?.ageVerified == true || status == "verified"
    val pending = status == "pending"

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Age verification") },
        text = {
            Text(
                text =
                    when {
                        alreadyVerified -> "Your age verification is complete."
                        pending -> "Your age verification is pending review."
                        !hasBirthdate -> "Add your birthdate in Edit profile before starting age verification."
                        else -> "Age verification unlocks age-gated lifestyle filters. By continuing, you confirm you are 18 or older. Only the result and review status are stored."
                    },
            )
        },
        confirmButton = {
            when {
                alreadyVerified || pending -> {
                    TextButton(onClick = onDismiss, modifier = Modifier.handCursor()) { Text("Close") }
                }

                !hasBirthdate -> {
                    Button(onClick = onEditProfile, modifier = Modifier.handCursor()) { Text("Edit profile") }
                }

                else -> {
                    Button(
                        onClick = onStart,
                        enabled = !state.isAgeVerificationMutating,
                        modifier = Modifier.handCursor(enabled = !state.isAgeVerificationMutating),
                    ) {
                        Text(if (state.isAgeVerificationMutating) "Starting" else "Confirm & start")
                    }
                }
            }
        },
        dismissButton = {
            if (!alreadyVerified && !pending) {
                TextButton(onClick = onDismiss, modifier = Modifier.handCursor()) { Text("Cancel") }
            }
        },
    )
}
