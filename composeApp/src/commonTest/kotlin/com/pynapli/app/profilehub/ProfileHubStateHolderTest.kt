package com.pynapli.app.profilehub

import com.pynapli.shared.core.result.AppError
import com.pynapli.shared.core.result.AppResult
import com.pynapli.shared.network.dto.AccountDataExportDto
import com.pynapli.shared.network.dto.AgeVerificationStatusDto
import com.pynapli.shared.network.dto.AuthUserDto
import com.pynapli.shared.network.dto.BlockSummaryDto
import com.pynapli.shared.network.dto.BlocksListDto
import com.pynapli.shared.network.dto.DeleteAccountRequestDto
import com.pynapli.shared.network.dto.DeleteAccountResponseDto
import com.pynapli.shared.network.dto.DiscoverySettingsDto
import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.HiddenProfileSummaryDto
import com.pynapli.shared.network.dto.HiddenProfilesListDto
import com.pynapli.shared.network.dto.MeDto
import com.pynapli.shared.network.dto.ProfileDto
import com.pynapli.shared.network.dto.ReauthCredentialsDto
import com.pynapli.shared.network.dto.ReportCategory
import com.pynapli.shared.network.dto.ReportHistoryItemDto
import com.pynapli.shared.network.dto.ReportHistoryListDto
import com.pynapli.shared.network.dto.StartAgeVerificationRequestDto
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SupportContactDto
import com.pynapli.shared.network.dto.UpdateDiscoverySettingsRequestDto
import com.pynapli.shared.network.dto.UpdateProfileRequestDto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileHubStateHolderTest {
    @Test
    fun loadKeepsProfileVisibleWhenAgeStatusUnavailable() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    loadAgeResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline")),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.load()

            assertEquals(
                "Maya",
                stateHolder.state.value.me
                    ?.profile
                    ?.displayName,
            )
            assertNull(stateHolder.state.value.ageVerificationStatus)
            assertNull(stateHolder.state.value.errorMessage)
        }

    @Test
    fun loadPopulatesSubscriptionEntitlementForSubscriptionSection() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    entitlementResult =
                        AppResult.Success(
                            SubscriptionEntitlementDto(
                                tier = "select",
                                source = EntitlementSource.OWN_SUBSCRIPTION,
                                displayName = "Pynapli Select",
                                linkedPartnerIncluded = true,
                            ),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.load()

            assertEquals(
                "Pynapli Select",
                stateHolder.state.value.entitlement
                    ?.displayName,
            )
            assertEquals("Pynapli Select", currentPlanSummary(stateHolder.state.value))
            assertEquals("Select", planBadgeLabel(stateHolder.state.value))
        }

    @Test
    fun loadKeepsHubUsableWhenEntitlementUnavailable() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    entitlementResult = AppResult.Failure(AppError("NETWORK_ERROR", "Offline")),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.load()

            assertNull(stateHolder.state.value.entitlement)
            assertEquals("Free", currentPlanSummary(stateHolder.state.value))
            assertEquals("Free", planBadgeLabel(stateHolder.state.value))
            assertNull(stateHolder.state.value.errorMessage)
        }

    @Test
    fun loadStartsIndependentAccountRequestsTogether() =
        runTest {
            val loadMeStarted = CompletableDeferred<Unit>()
            val loadAgeStarted = CompletableDeferred<Unit>()
            val latestExportStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val repository =
                FakeProfileHubRepository(
                    beforeLoadMe = {
                        loadMeStarted.complete(Unit)
                        release.await()
                    },
                    beforeLoadAge = {
                        loadAgeStarted.complete(Unit)
                        release.await()
                    },
                    beforeLatestDataExport = {
                        latestExportStarted.complete(Unit)
                        release.await()
                    },
                )
            val stateHolder = ProfileHubStateHolder(repository)

            val load = async { stateHolder.load() }

            withTimeout(1_000) {
                loadMeStarted.await()
                loadAgeStarted.await()
                latestExportStarted.await()
            }
            release.complete(Unit)
            load.await()

            assertEquals(
                "Maya",
                stateHolder.state.value.me
                    ?.profile
                    ?.displayName,
            )
            assertNull(stateHolder.state.value.errorMessage)
        }

    @Test
    fun startAgeVerificationSendsAdultConfirmationAndShowsFeedback() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    startAgeResult =
                        AppResult.Success(
                            AgeVerificationStatusDto(
                                status = "pending",
                                method = "manual_review",
                                provider = "internal_manual",
                                requestedAt = "2026-05-12T12:00:00Z",
                                message = "Age verification is pending review.",
                            ),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openAgeVerification()

            stateHolder.startAgeVerification()

            assertEquals(true, repository.lastStartRequest?.confirmedAdult)
            assertEquals(
                "pending",
                stateHolder.state.value.ageVerificationStatus
                    ?.status,
            )
            assertEquals(false, stateHolder.state.value.ageVerificationDialogVisible)
            assertEquals("Age verification is pending review.", stateHolder.state.value.feedbackMessage)
        }

    @Test
    fun failedAgeVerificationStartKeepsDialogOpenWithError() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    startAgeResult = AppResult.Failure(AppError("BIRTHDATE_REQUIRED", "Add your birthdate.")),
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openAgeVerification()

            stateHolder.startAgeVerification()

            assertEquals(true, stateHolder.state.value.ageVerificationDialogVisible)
            assertEquals("Add your birthdate.", stateHolder.state.value.errorMessage)
        }

    @Test
    fun loadBlocksShowsSafetyCenterBlockList() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    listBlocksResult =
                        AppResult.Success(
                            BlocksListDto(
                                blocks =
                                    listOf(
                                        BlockSummaryDto(
                                            blockedUserId = "blocked-1",
                                            blockedDisplayName = "Jordan",
                                            createdAt = "2026-05-26T12:00:00Z",
                                        ),
                                    ),
                            ),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.openSafetyCenter()
            stateHolder.loadBlocks()

            assertEquals(true, stateHolder.state.value.safetyCenterVisible)
            assertEquals(
                "Jordan",
                stateHolder.state.value.blockedUsers
                    .single()
                    .blockedDisplayName,
            )
            assertEquals(null, stateHolder.state.value.errorMessage)
        }

    /** SEC-5 (#45): the block list loads one page, then appends the next by cursor until none is left. */
    @Test
    fun loadMoreBlocksAppendsTheNextPageUntilTheLast() =
        runTest {
            fun block(id: String) = BlockSummaryDto(blockedUserId = id, blockedDisplayName = id, createdAt = "2026-05-26T12:00:00Z")
            val repository =
                FakeProfileHubRepository(
                    blocksPages =
                        mapOf(
                            null to BlocksListDto(blocks = listOf(block("a"), block("b")), nextCursor = "page-2"),
                            "page-2" to BlocksListDto(blocks = listOf(block("b"), block("c")), nextCursor = null),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.loadBlocks()
            assertEquals("page-2", stateHolder.state.value.blocksNextCursor)
            assertEquals("2+ blocked, 0 hidden, 0 reports", safetyCenterSummary(stateHolder.state.value))

            stateHolder.loadMoreBlocks()
            // A row repeated across pages (unblocked and re-blocked meanwhile) is shown once.
            assertEquals(
                listOf("a", "b", "c"),
                stateHolder.state.value.blockedUsers
                    .map { it.blockedUserId },
            )
            assertEquals(null, stateHolder.state.value.blocksNextCursor)

            // The last page: nothing more is requested.
            stateHolder.loadMoreBlocks()
            assertEquals(listOf(null, "page-2"), repository.requestedBlockCursors)
        }

    @Test
    fun loadSafetyListsStartsIndependentRequestsTogether() =
        runTest {
            val blocksStarted = CompletableDeferred<Unit>()
            val hiddenProfilesStarted = CompletableDeferred<Unit>()
            val reportsStarted = CompletableDeferred<Unit>()
            val supportStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val repository =
                FakeProfileHubRepository(
                    beforeListBlocks = {
                        blocksStarted.complete(Unit)
                        release.await()
                    },
                    beforeListHiddenProfiles = {
                        hiddenProfilesStarted.complete(Unit)
                        release.await()
                    },
                    beforeListReportHistory = {
                        reportsStarted.complete(Unit)
                        release.await()
                    },
                    beforeGetSupportContact = {
                        supportStarted.complete(Unit)
                        release.await()
                    },
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.openSafetyCenter()
            val load = async { stateHolder.loadSafetyLists() }

            withTimeout(1_000) {
                blocksStarted.await()
                hiddenProfilesStarted.await()
                reportsStarted.await()
                supportStarted.await()
            }
            release.complete(Unit)
            load.await()

            assertEquals(true, stateHolder.state.value.safetyCenterVisible)
            assertNull(stateHolder.state.value.errorMessage)
        }

    @Test
    fun unblockUserRemovesBlockedUserAndShowsFeedback() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    listBlocksResult =
                        AppResult.Success(
                            BlocksListDto(
                                blocks =
                                    listOf(
                                        BlockSummaryDto(
                                            blockedUserId = "blocked-1",
                                            blockedDisplayName = "Jordan",
                                            createdAt = "2026-05-26T12:00:00Z",
                                        ),
                                    ),
                            ),
                        ),
                    unblockResult = AppResult.Success(Unit),
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.openSafetyCenter()
            stateHolder.loadBlocks()

            stateHolder.unblockUser("blocked-1")

            assertEquals("blocked-1", repository.lastUnblockedUserId)
            assertEquals(emptyList(), stateHolder.state.value.blockedUsers)
            assertEquals("User unblocked", stateHolder.state.value.feedbackMessage)
        }

    @Test
    fun loadHiddenProfilesShowsSafetyCenterHiddenList() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    listHiddenProfilesResult =
                        AppResult.Success(
                            HiddenProfilesListDto(
                                hiddenProfiles =
                                    listOf(
                                        HiddenProfileSummaryDto(
                                            hiddenUserId = "hidden-1",
                                            hiddenDisplayName = "Riley",
                                            createdAt = "2026-05-26T12:00:00Z",
                                        ),
                                    ),
                            ),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.openSafetyCenter()
            stateHolder.loadHiddenProfiles()

            assertEquals(true, stateHolder.state.value.safetyCenterVisible)
            assertEquals(
                "Riley",
                stateHolder.state.value.hiddenProfiles
                    .single()
                    .hiddenDisplayName,
            )
            assertEquals(null, stateHolder.state.value.errorMessage)
        }

    @Test
    fun unhideProfileRemovesHiddenProfileAndShowsFeedback() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    listHiddenProfilesResult =
                        AppResult.Success(
                            HiddenProfilesListDto(
                                hiddenProfiles =
                                    listOf(
                                        HiddenProfileSummaryDto(
                                            hiddenUserId = "hidden-1",
                                            hiddenDisplayName = "Riley",
                                            createdAt = "2026-05-26T12:00:00Z",
                                        ),
                                    ),
                            ),
                        ),
                    unhideResult = AppResult.Success(Unit),
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.openSafetyCenter()
            stateHolder.loadHiddenProfiles()

            stateHolder.unhideProfile("hidden-1")

            assertEquals("hidden-1", repository.lastUnhiddenUserId)
            assertEquals(emptyList(), stateHolder.state.value.hiddenProfiles)
            assertEquals("Profile unhidden", stateHolder.state.value.feedbackMessage)
        }

    @Test
    fun loadReportHistoryShowsSafetyCenterReports() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    listReportsResult =
                        AppResult.Success(
                            ReportHistoryListDto(
                                reports =
                                    listOf(
                                        ReportHistoryItemDto(
                                            reportId = "report-1",
                                            reportedDisplayName = "Casey",
                                            targetType = "profile",
                                            category = ReportCategory.SPAM_OR_FAKE_PROFILE,
                                            status = "received",
                                            createdAt = "2026-05-26T12:00:00Z",
                                        ),
                                    ),
                            ),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.openSafetyCenter()
            stateHolder.loadReportHistory()

            assertEquals(true, stateHolder.state.value.safetyCenterVisible)
            assertEquals(
                "Casey",
                stateHolder.state.value.reportHistory
                    .single()
                    .reportedDisplayName,
            )
            assertEquals(null, stateHolder.state.value.errorMessage)
        }

    @Test
    fun loadSupportContactShowsServerBackedEmail() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    supportContactResult =
                        AppResult.Success(
                            SupportContactDto(
                                email = "support@pynapli.com",
                                subject = "Pynapli support request",
                                body = "Account reference: user-1",
                            ),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.openSafetyCenter()
            stateHolder.loadSupportContact()

            assertEquals(
                "support@pynapli.com",
                stateHolder.state.value.supportContact
                    ?.email,
            )
            assertEquals(null, stateHolder.state.value.errorMessage)
        }

    @Test
    fun requestDataExportShowsServerBackedStatus() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    requestDataExportResult = AppResult.Success(testDataExport()),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.requestDataExport()

            assertEquals(
                "requested",
                stateHolder.state.value.latestDataExport
                    ?.status,
            )
            assertEquals("Your data export request has been received.", stateHolder.state.value.feedbackMessage)
        }

    @Test
    fun tappingAReadyExportFetchesItsLinkWithoutANewRequest() =
        runTest {
            // SEC-1 review: the status read carries no link; the tap asks the stepped-up link call for it.
            val ready = testDataExport().copy(status = "ready")
            val repository =
                FakeProfileHubRepository(
                    latestDataExportResult = AppResult.Success(ready),
                    dataExportLinkResult = AppResult.Success(ready.copy(downloadUrl = "https://storage.example/export?sig=1")),
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()

            assertEquals("https://storage.example/export?sig=1", stateHolder.onDataExportTapped())
            assertEquals(0, repository.requestDataExportCalls)
            assertEquals(1, repository.dataExportLinkCalls)
            assertNull(
                stateHolder.state.value.latestDataExport
                    ?.downloadUrl,
                "the link is opened, never kept in state",
            )
        }

    @Test
    fun downloadingAReadyExportRunsConfirmItsYouThenOpensTheLink() =
        runTest {
            val ready = testDataExport().copy(status = "ready")
            val repository =
                FakeProfileHubRepository(
                    latestDataExportResult = AppResult.Success(ready),
                    dataExportLinkResult = AppResult.Success(ready.copy(downloadUrl = "https://storage.example/export?sig=2")),
                    stepUpPassword = "right-password",
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()

            assertNull(stateHolder.onDataExportTapped())
            assertEquals(ReauthPrompt(ReauthAction.DataExportDownload), stateHolder.state.value.reauthPrompt)

            assertEquals(
                ReauthOutcome.OpenLink("https://storage.example/export?sig=2"),
                stateHolder.confirmReauth("me@example.com", "right-password"),
            )
            assertNull(stateHolder.state.value.reauthPrompt)
            assertEquals(0, repository.requestDataExportCalls, "downloading never queues a new export")
        }

    @Test
    fun tappingAnExportInProgressRefreshesInsteadOfQueueingAnother() =
        runTest {
            val processing = testDataExport().copy(status = "processing", message = "Your data export is being prepared.")
            val repository = FakeProfileHubRepository(latestDataExportResult = AppResult.Success(processing))
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()

            assertNull(stateHolder.onDataExportTapped())

            assertEquals(0, repository.requestDataExportCalls)
            assertEquals("Your data export is being prepared.", stateHolder.state.value.feedbackMessage)
        }

    @Test
    fun tappingWithNoExportRequestsOne() =
        runTest {
            val repository = FakeProfileHubRepository(requestDataExportResult = AppResult.Success(testDataExport()))
            val stateHolder = ProfileHubStateHolder(repository)

            assertNull(stateHolder.onDataExportTapped())

            assertEquals(1, repository.requestDataExportCalls)
            assertEquals(
                "requested",
                stateHolder.state.value.latestDataExport
                    ?.status,
            )
        }

    @Test
    fun deleteAccountSendsConfirmationAndReportsSuccess() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    deleteAccountResult =
                        AppResult.Success(
                            DeleteAccountResponseDto(
                                deleted = true,
                                revokedSessionCount = 2,
                                message = "Your account has been deleted and removed from discovery.",
                            ),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            val deleted = stateHolder.deleteAccount("DELETE")

            assertEquals(true, deleted)
            assertEquals("DELETE", repository.lastDeleteAccountRequest?.confirmation)
            assertEquals("Your account has been deleted and removed from discovery.", stateHolder.state.value.feedbackMessage)
        }

    @Test
    fun failedDeleteAccountShowsErrorAndKeepsSession() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    deleteAccountResult =
                        AppResult.Failure(
                            AppError("INVALID_ACCOUNT_DELETE_CONFIRMATION", "Type DELETE to confirm account deletion."),
                        ),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            val deleted = stateHolder.deleteAccount("delete")

            assertEquals(false, deleted)
            assertEquals("Type DELETE to confirm account deletion.", stateHolder.state.value.errorMessage)
        }

    // SEC-1 step-up: export and deletion ask "Confirm it's you" and retry with the credentials.

    @Test
    fun anExportThatNeedsTheStepUpOpensConfirmItsYouAndRetries() =
        runTest {
            val repository = FakeProfileHubRepository(requestDataExportResult = AppResult.Success(testDataExport()), stepUpPassword = "right-password")
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.requestDataExport()
            assertEquals(ReauthPrompt(ReauthAction.DataExport), stateHolder.state.value.reauthPrompt)
            assertNull(stateHolder.state.value.errorMessage, "the sheet explains it, not a banner")

            assertEquals(ReauthOutcome.None, stateHolder.confirmReauth("me@example.com", "wrong-password"))
            assertEquals(
                "That email and password don't match this account.",
                stateHolder.state.value.reauthPrompt
                    ?.errorMessage,
            )

            assertEquals(ReauthOutcome.None, stateHolder.confirmReauth(" me@example.com ", "right-password"))
            assertNull(stateHolder.state.value.reauthPrompt)
            assertEquals(
                "requested",
                stateHolder.state.value.latestDataExport
                    ?.status,
            )
            assertEquals(ReauthCredentialsDto("me@example.com", "right-password"), repository.sentReauth.last())
        }

    @Test
    fun aDeletionThatNeedsTheStepUpKeepsTheTypedConfirmationForTheRetry() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    deleteAccountResult = AppResult.Success(DeleteAccountResponseDto(deleted = true, revokedSessionCount = 1, message = "Deleted.")),
                    stepUpPassword = "right-password",
                )
            val stateHolder = ProfileHubStateHolder(repository)

            assertFalse(stateHolder.deleteAccount("DELETE"))
            assertEquals(ReauthPrompt(ReauthAction.DeleteAccount, deleteConfirmation = "DELETE"), stateHolder.state.value.reauthPrompt)

            assertEquals(ReauthOutcome.Deleted, stateHolder.confirmReauth("me@example.com", "right-password"))
            assertEquals("DELETE", repository.lastDeleteAccountRequest?.confirmation)
            assertNull(stateHolder.state.value.reauthPrompt)
        }

    @Test
    fun dismissingConfirmItsYouForgetsWhatWaited() =
        runTest {
            val stepUp = ProfileHubStateHolder(FakeProfileHubRepository(stepUpPassword = "right-password"))
            stepUp.requestDataExport()
            stepUp.dismissReauth()
            assertNull(stepUp.state.value.reauthPrompt)
            assertEquals(ReauthOutcome.None, stepUp.confirmReauth("me@example.com", "right-password"), "nothing waits once dismissed")
        }

    // SEC-1 review (finding 7): an account without a password whose sign-in is too old.

    @Test
    fun aStaleSocialOnlyDeletionAsksToSignInAgainAndNeverDeletes() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    deleteAccountResult = AppResult.Failure(AppError("RECENT_SIGN_IN_REQUIRED", "For your security, sign out and sign in again, then try this within 10 minutes.")),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            // The delete dialog hands over to the sheet (the screen closes the dialog on a prompt), which
            // explains the fresh sign-in instead of the button silently doing nothing.
            assertFalse(stateHolder.deleteAccount("DELETE"))
            val prompt = assertNotNull(stateHolder.state.value.reauthPrompt)
            assertTrue(prompt.freshSignInRequired)
            assertEquals(ReauthAction.DeleteAccount, prompt.action)
            assertNull(prompt.deleteConfirmation, "the typed DELETE is not kept for any retry")
            assertNull(stateHolder.state.value.errorMessage)
            assertEquals(1, repository.deleteAccountCalls)

            // Nothing on that sheet can delete: there is no form to confirm, and "Sign in again" only
            // dismisses it before the screen signs out.
            assertEquals(ReauthOutcome.None, stateHolder.confirmReauth("me@example.com", "anything"))
            stateHolder.dismissReauth()
            assertNull(stateHolder.state.value.reauthPrompt)
            assertEquals(1, repository.deleteAccountCalls, "no further delete call, ever")
        }

    @Test
    fun aStaleSocialOnlyExportAsksToSignInAgainToo() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    requestDataExportResult = AppResult.Failure(AppError("RECENT_SIGN_IN_REQUIRED", "For your security, sign out and sign in again, then try this within 10 minutes.")),
                )
            val stateHolder = ProfileHubStateHolder(repository)

            stateHolder.requestDataExport()

            assertEquals(ReauthPrompt(ReauthAction.DataExport, freshSignInRequired = true), stateHolder.state.value.reauthPrompt)
            assertNull(stateHolder.state.value.errorMessage)
            assertEquals(ReauthOutcome.None, stateHolder.confirmReauth("me@example.com", "anything"))
            assertEquals(1, repository.requestDataExportCalls)
        }

    // SEC-1 review (finding 5): a verified birthdate is read-only; a refused change is said at the field.

    @Test
    fun aVerifiedBirthdateIsReadOnlyAndNeverSent() =
        runTest {
            val verified = testMe().let { it.copy(profile = it.profile.copy(ageVerified = true)) }
            val repository =
                FakeProfileHubRepository(
                    loadMeResult = AppResult.Success(verified),
                    updateProfileResult = { AppResult.Success(verified) },
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()
            assertTrue(stateHolder.state.value.birthdateLocked)

            stateHolder.updateBirthdate("1980-05-05")
            assertEquals("1990-01-01", stateHolder.state.value.draft.birthdate, "a stray change is ignored")

            stateHolder.updateDisplayName("Maya B")
            stateHolder.saveDraft()
            assertNull(repository.updateRequests.single().birthdate, "null means unchanged on the server")
            assertEquals("Maya B", repository.updateRequests.single().displayName)
        }

    @Test
    fun aRefusedBirthdateChangeIsShownAtTheFieldAndOnlyTheDateIsPutBack() =
        runTest {
            val cooldown = "You changed your birthdate recently. You can change it again 30 days after that change."
            val repository =
                FakeProfileHubRepository(
                    updateProfileResult = { AppResult.Failure(AppError("BIRTHDATE_CHANGE_COOLDOWN", cooldown)) },
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()
            assertFalse(stateHolder.state.value.birthdateLocked)

            stateHolder.updateBirthdate("1991-02-02")
            stateHolder.updateDisplayName("Maya B")
            stateHolder.saveDraft()

            assertEquals("1991-02-02", repository.updateRequests.single().birthdate)
            val state = stateHolder.state.value
            assertEquals(cooldown, state.birthdateError)
            assertNull(state.errorMessage, "said under the field, not as a silent or generic failure")
            assertEquals("1990-01-01", state.draft.birthdate)
            assertEquals("Maya B", state.draft.displayName, "the other edits are kept")
            assertFalse(state.isSaving)

            stateHolder.updateBirthdate("1991-03-03")
            assertNull(stateHolder.state.value.birthdateError, "editing the date again clears the message")
        }

    @Test
    fun aLockedRefusalMakesTheFieldReadOnly() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    updateProfileResult = { AppResult.Failure(AppError("BIRTHDATE_LOCKED", "Your birthdate was confirmed when you verified your age.")) },
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()

            stateHolder.updateBirthdate("1991-02-02")
            stateHolder.saveDraft()

            assertTrue(stateHolder.state.value.birthdateLocked, "verified elsewhere: read-only from now on")
            assertEquals("1990-01-01", stateHolder.state.value.draft.birthdate)
            assertEquals("Your birthdate was confirmed when you verified your age.", stateHolder.state.value.birthdateError)
        }

    // S2-4c gender lock: available (note + confirm), confirm, locked.

    @Test
    fun changingASetGenderAsksFirstThenUsesTheOneChange() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    updateProfileResult = { request ->
                        AppResult.Success(testMe(gender = request.gender, genderChangeAvailable = false))
                    },
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()
            assertEquals("woman", stateHolder.state.value.savedGender)
            assertFalse(stateHolder.state.value.genderLocked, "the one change is still available")

            stateHolder.updateGender("man")
            stateHolder.saveDraft()

            assertTrue(stateHolder.state.value.genderChangeConfirmVisible, "a change asks first")
            assertTrue(repository.updateRequests.isEmpty(), "nothing is saved before the confirm")

            stateHolder.dismissGenderChangeConfirm()
            assertFalse(stateHolder.state.value.genderChangeConfirmVisible)
            assertTrue(repository.updateRequests.isEmpty())
            assertEquals("man", stateHolder.state.value.draft.gender, "cancel keeps the draft")

            stateHolder.saveDraft()
            stateHolder.confirmGenderChange()

            assertEquals(listOf("man"), repository.updateRequests.map { it.gender })
            assertFalse(stateHolder.state.value.genderChangeConfirmVisible)
            assertEquals("man", stateHolder.state.value.savedGender)
            assertTrue(stateHolder.state.value.genderLocked, "the change is used: read-only from now on")
        }

    @Test
    fun savingTheSameGenderOrAFirstGenderDoesNotAsk() =
        runTest {
            val repository = FakeProfileHubRepository(updateProfileResult = { AppResult.Success(testMe()) })
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()

            stateHolder.saveDraft()

            assertFalse(stateHolder.state.value.genderChangeConfirmVisible)
            assertEquals(listOf("woman"), repository.updateRequests.map { it.gender })

            // No gender yet (a legacy member): setting it is free, so no confirm either.
            val unset = FakeProfileHubRepository(loadMeResult = AppResult.Success(testMe(gender = null)), updateProfileResult = { AppResult.Success(testMe()) })
            val first = ProfileHubStateHolder(unset)
            first.load()
            first.openEditor()
            first.updateGender("woman")
            first.saveDraft()
            assertFalse(first.state.value.genderChangeConfirmVisible)
            assertEquals(listOf("woman"), unset.updateRequests.map { it.gender })
        }

    @Test
    fun aStoredBioOverTheLimitNeverBlocksSavingOtherFields() =
        runTest {
            val legacyBio = "y".repeat(400)
            val repository =
                FakeProfileHubRepository(
                    loadMeResult = AppResult.Success(testMe(bio = legacyBio)),
                    updateProfileResult = { AppResult.Success(testMe(bio = legacyBio)) },
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()

            assertFalse(stateHolder.state.value.bioNeedsShortening)
            stateHolder.updateDisplayName("Maya B")
            stateHolder.saveDraft()

            assertNull(stateHolder.state.value.errorMessage)
            assertEquals(listOf("Maya B" to legacyBio), repository.updateRequests.map { it.displayName to it.bio })
        }

    @Test
    fun anEditedBioOverTheLimitBlocksSaveUntilItFits() =
        runTest {
            val legacyBio = "y".repeat(400)
            val repository =
                FakeProfileHubRepository(
                    loadMeResult = AppResult.Success(testMe(bio = legacyBio)),
                    updateProfileResult = { AppResult.Success(testMe()) },
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()

            stateHolder.updateBio(legacyBio.dropLast(10))
            assertTrue(stateHolder.state.value.bioNeedsShortening)
            stateHolder.saveDraft()
            assertEquals(BIO_TOO_LONG_MESSAGE, stateHolder.state.value.errorMessage)
            assertTrue(repository.updateRequests.isEmpty(), "nothing is sent while the edited bio is over")

            stateHolder.updateBio("y".repeat(255))
            assertFalse(stateHolder.state.value.bioNeedsShortening)
            stateHolder.saveDraft()
            assertEquals(listOf("y".repeat(255)), repository.updateRequests.map { it.bio })
        }

    @Test
    fun aLockedGenderIsReadOnly() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    loadMeResult = AppResult.Success(testMe(genderChangeAvailable = false)),
                    updateProfileResult = { AppResult.Success(testMe(genderChangeAvailable = false)) },
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()

            assertTrue(stateHolder.state.value.genderLocked)
            stateHolder.updateGender("man")
            assertEquals("woman", stateHolder.state.value.draft.gender, "a locked gender ignores a tap")

            stateHolder.saveDraft()
            assertFalse(stateHolder.state.value.genderChangeConfirmVisible)
            assertEquals(listOf("woman"), repository.updateRequests.map { it.gender })
        }

    @Test
    fun aServerLockRefusalShowsTheLockedState() =
        runTest {
            val repository =
                FakeProfileHubRepository(
                    updateProfileResult = {
                        AppResult.Failure(
                            AppError(GENDER_CHANGE_LOCKED, "Your gender can't be changed again in the app. Contact support to change it."),
                        )
                    },
                )
            val stateHolder = ProfileHubStateHolder(repository)
            stateHolder.load()
            stateHolder.openEditor()
            stateHolder.updateGender("non_binary")
            stateHolder.updateBio("Kept")

            stateHolder.saveDraft()
            stateHolder.confirmGenderChange()

            val state = stateHolder.state.value
            assertTrue(state.genderLocked)
            assertEquals("woman", state.draft.gender)
            assertEquals("Kept", state.draft.bio, "the rest of the draft is kept")
            assertEquals("Your gender can't be changed again in the app. Contact support to change it.", state.errorMessage)
        }
}

private class FakeProfileHubRepository(
    private val loadMeResult: AppResult<MeDto> = AppResult.Success(testMe()),
    private val entitlementResult: AppResult<SubscriptionEntitlementDto> = AppResult.Success(testEntitlement()),
    private val loadAgeResult: AppResult<AgeVerificationStatusDto> =
        AppResult.Success(
            AgeVerificationStatusDto(status = "not_started", message = "Age verification has not started."),
        ),
    private val startAgeResult: AppResult<AgeVerificationStatusDto> =
        AppResult.Failure(
            AppError("UNIMPLEMENTED", "Not implemented."),
        ),
    private val listBlocksResult: AppResult<BlocksListDto> = AppResult.Success(BlocksListDto(emptyList())),
    private val unblockResult: AppResult<Unit> =
        AppResult.Failure(
            AppError("UNIMPLEMENTED", "Not implemented."),
        ),
    private val listHiddenProfilesResult: AppResult<HiddenProfilesListDto> =
        AppResult.Success(
            HiddenProfilesListDto(emptyList()),
        ),
    private val unhideResult: AppResult<Unit> =
        AppResult.Failure(
            AppError("UNIMPLEMENTED", "Not implemented."),
        ),
    private val listReportsResult: AppResult<ReportHistoryListDto> =
        AppResult.Success(
            ReportHistoryListDto(emptyList()),
        ),
    private val supportContactResult: AppResult<SupportContactDto> =
        AppResult.Success(
            SupportContactDto(
                email = "support@pynapli.com",
                subject = "Pynapli support request",
                body = "Account reference: user-1",
            ),
        ),
    private val latestDataExportResult: AppResult<AccountDataExportDto?> = AppResult.Success(null),
    private val requestDataExportResult: AppResult<AccountDataExportDto> =
        AppResult.Failure(
            AppError("UNIMPLEMENTED", "Not implemented."),
        ),
    private val deleteAccountResult: AppResult<DeleteAccountResponseDto> =
        AppResult.Failure(
            AppError("UNIMPLEMENTED", "Not implemented."),
        ),
    private val beforeLoadMe: suspend () -> Unit = {},
    private val beforeLoadAge: suspend () -> Unit = {},
    private val beforeLatestDataExport: suspend () -> Unit = {},
    private val beforeListBlocks: suspend () -> Unit = {},
    // SEC-5 (#45): when set, answers listBlocks by cursor (paging).
    private val blocksPages: Map<String?, BlocksListDto>? = null,
    private val beforeListHiddenProfiles: suspend () -> Unit = {},
    private val beforeListReportHistory: suspend () -> Unit = {},
    private val beforeGetSupportContact: suspend () -> Unit = {},
    private val updateProfileResult: (UpdateProfileRequestDto) -> AppResult<MeDto> = {
        AppResult.Failure(AppError("UNIMPLEMENTED", "Not implemented."))
    },
    // SEC-1: when set, export and delete answer like the server for a password account: REAUTH_REQUIRED
    // without credentials, REAUTH_FAILED unless they match, else the configured result.
    private val stepUpPassword: String? = null,
    private val dataExportLinkResult: AppResult<AccountDataExportDto> = AppResult.Failure(AppError("EXPORT_NOT_FOUND", "Not found.")),
) : ProfileHubRepository {
    val sentReauth = mutableListOf<ReauthCredentialsDto?>()
    val updateRequests = mutableListOf<UpdateProfileRequestDto>()
    var lastStartRequest: StartAgeVerificationRequestDto? = null
        private set
    var lastUnblockedUserId: String? = null
        private set
    var lastUnhiddenUserId: String? = null
        private set
    var lastDeleteAccountRequest: DeleteAccountRequestDto? = null
        private set

    override suspend fun loadMe(): AppResult<MeDto> {
        beforeLoadMe()
        return loadMeResult
    }

    override suspend fun getSubscriptionEntitlement(): AppResult<SubscriptionEntitlementDto> = entitlementResult

    override suspend fun loadAgeVerificationStatus(): AppResult<AgeVerificationStatusDto> {
        beforeLoadAge()
        return loadAgeResult
    }

    override suspend fun startAgeVerification(
        request: StartAgeVerificationRequestDto,
    ): AppResult<AgeVerificationStatusDto> {
        lastStartRequest = request
        return startAgeResult
    }

    override suspend fun updateProfile(request: UpdateProfileRequestDto): AppResult<MeDto> {
        updateRequests += request
        return updateProfileResult(request)
    }

    override suspend fun updateDiscoverySettings(request: UpdateDiscoverySettingsRequestDto): AppResult<MeDto> = AppResult.Failure(AppError("UNIMPLEMENTED", "Not implemented."))

    val requestedBlockCursors = mutableListOf<String?>()

    override suspend fun listBlocks(cursor: String?): AppResult<BlocksListDto> {
        beforeListBlocks()
        requestedBlockCursors += cursor
        blocksPages?.let { pages -> return AppResult.Success(pages.getValue(cursor)) }
        return listBlocksResult
    }

    override suspend fun unblockUser(userId: String): AppResult<Unit> {
        lastUnblockedUserId = userId
        return unblockResult
    }

    override suspend fun listHiddenProfiles(cursor: String?): AppResult<HiddenProfilesListDto> {
        beforeListHiddenProfiles()
        return listHiddenProfilesResult
    }

    override suspend fun unhideProfile(userId: String): AppResult<Unit> {
        lastUnhiddenUserId = userId
        return unhideResult
    }

    override suspend fun listReportHistory(): AppResult<ReportHistoryListDto> {
        beforeListReportHistory()
        return listReportsResult
    }

    override suspend fun getSupportContact(): AppResult<SupportContactDto> {
        beforeGetSupportContact()
        return supportContactResult
    }

    override suspend fun latestDataExportRequest(): AppResult<AccountDataExportDto?> {
        beforeLatestDataExport()
        return latestDataExportResult
    }

    var requestDataExportCalls = 0
        private set

    override suspend fun requestDataExport(reauth: ReauthCredentialsDto?): AppResult<AccountDataExportDto> {
        requestDataExportCalls += 1
        sentReauth += reauth
        return stepUpRefusal(reauth) ?: requestDataExportResult
    }

    var dataExportLinkCalls = 0
        private set

    override suspend fun requestDataExportLink(reauth: ReauthCredentialsDto?): AppResult<AccountDataExportDto> {
        dataExportLinkCalls += 1
        sentReauth += reauth
        return stepUpRefusal(reauth) ?: dataExportLinkResult
    }

    var deleteAccountCalls = 0
        private set

    override suspend fun deleteAccount(request: DeleteAccountRequestDto): AppResult<DeleteAccountResponseDto> {
        deleteAccountCalls += 1
        lastDeleteAccountRequest = request
        sentReauth += request.reauth
        return stepUpRefusal(request.reauth) ?: deleteAccountResult
    }

    private fun stepUpRefusal(reauth: ReauthCredentialsDto?): AppResult.Failure? =
        when {
            stepUpPassword == null -> null
            reauth == null -> AppResult.Failure(AppError("REAUTH_REQUIRED", "For your security, confirm it's you with your email and password."))
            reauth.password != stepUpPassword -> AppResult.Failure(AppError("REAUTH_FAILED", "That email and password don't match this account."))
            else -> null
        }
}

private fun testEntitlement(): SubscriptionEntitlementDto =
    SubscriptionEntitlementDto(
        tier = "free",
        source = EntitlementSource.FREE,
        displayName = "Free",
        linkedPartnerIncluded = false,
    )

private fun testDataExport(): AccountDataExportDto =
    AccountDataExportDto(
        requestId = "export-1",
        status = "requested",
        requestedAt = "2026-05-26T12:00:00Z",
        message = "Your data export request has been received.",
    )

private fun testMe(
    gender: String? = "woman",
    genderChangeAvailable: Boolean = true,
    bio: String? = null,
): MeDto =
    MeDto(
        user = AuthUserDto(userId = "user-1", status = "active"),
        profile =
            ProfileDto(
                userId = "user-1",
                displayName = "Maya",
                birthdate = "1990-01-01",
                displayAge = 36,
                bio = bio,
                gender = gender,
                genderChangeAvailable = genderChangeAvailable,
                orientation = "open",
                relationshipContext = "linked",
                discoveryStyle = "both",
                profileCompletenessScore = 100,
                moderationStatus = "approved",
                visibilityStatus = "visible",
                ageVerified = false,
            ),
        discoverySettings =
            DiscoverySettingsDto(
                gridVisible = true,
                swipeVisible = true,
                eventsVisible = true,
                showDistance = true,
                showInViewedLists = true,
                incognito = false,
                allowGridMessages = true,
                gridMessagePolicy = "everyone",
                allowFlirts = true,
                allowIntroNotes = true,
                allowAlbumRequests = true,
                soloEnabled = true,
                togetherEnabled = false,
                socialEnabled = true,
            ),
    )
