package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

object ReportTargetType {
    const val PROFILE = "profile"
    const val MESSAGE = "message"
    const val MEDIA = "media"
    const val ALBUM = "album"
    const val SESSION = "session"
}

object ReportCategory {
    const val UNDERAGE_USER = "underage_user"
    const val HARASSMENT_OR_THREATS = "harassment_or_threats"
    const val EXPLICIT_PUBLIC_CONTENT = "explicit_public_content"
    const val SPAM_OR_FAKE_PROFILE = "spam_or_fake_profile"
    const val IMPERSONATION = "impersonation"
    const val SOLICITATION = "solicitation"
    const val NON_CONSENSUAL_CONTENT = "non_consensual_content"
    const val PRIVATE_INFO_DOXXING = "private_info_doxxing"
    const val OTHER = "other"

    val ALL: List<String> =
        listOf(
            UNDERAGE_USER,
            HARASSMENT_OR_THREATS,
            EXPLICIT_PUBLIC_CONTENT,
            SPAM_OR_FAKE_PROFILE,
            IMPERSONATION,
            SOLICITATION,
            NON_CONSENSUAL_CONTENT,
            PRIVATE_INFO_DOXXING,
            OTHER,
        )
}

@Serializable
data class BlockUserRequestDto(
    val reason: String? = null,
    // MC-2: also block the target's linked partner, only when the server would show that partner to the
    // blocker on the target's profile; otherwise ignored with the same answer (never reveals a hidden link).
    val alsoBlockLinkedPartner: Boolean = false,
)

@Serializable
data class BlockSummaryDto(
    val blockedUserId: String,
    val blockedDisplayName: String? = null,
    val reason: String? = null,
    val createdAt: String,
)

@Serializable
data class BlocksListDto(
    val blocks: List<BlockSummaryDto>,
    // SEC-5 (#45): the next page's cursor (GET /v1/blocks?cursor=), null on the last page.
    val nextCursor: String? = null,
)

@Serializable
data class HiddenProfileSummaryDto(
    val hiddenUserId: String,
    val hiddenDisplayName: String? = null,
    val createdAt: String,
    // The small avatar for the unhide list (plan G2-4): the grid thumbnail of their first approved
    // profile photo, with its stable cache key. Null when they have none, or when they blocked the
    // viewer, the viewer blocked them, they hide from the viewer, or their account is not active.
    val thumbnailUrl: String? = null,
    val thumbnailCacheKey: String? = null,
)

@Serializable
data class HiddenProfilesListDto(
    val hiddenProfiles: List<HiddenProfileSummaryDto>,
    // SEC-5 (#45): the next page's cursor (GET /v1/hidden-profiles?cursor=), null on the last page.
    val nextCursor: String? = null,
)

@Serializable
data class CreateReportRequestDto(
    val reportedUserId: String,
    val targetType: String,
    val targetId: String? = null,
    val category: String,
    val note: String? = null,
)

@Serializable
data class ReportDto(
    val reportId: String,
    val reportedUserId: String,
    val targetType: String,
    val targetId: String? = null,
    val category: String,
    val status: String,
    val createdAt: String,
)

@Serializable
data class ReportHistoryItemDto(
    val reportId: String,
    val reportedDisplayName: String? = null,
    val targetType: String,
    val category: String,
    val status: String,
    val createdAt: String,
)

@Serializable
data class ReportHistoryListDto(
    val reports: List<ReportHistoryItemDto>,
)

@Serializable
data class SupportContactDto(
    val email: String,
    val subject: String,
    val body: String,
)

const val APPEAL_REASON_MAX_LENGTH = 2_000

/** Appeal from a suspended or banned account, which has no session: proves ownership with its password. */
@Serializable
data class AccountAppealRequestDto(
    val email: String,
    val password: String,
    val reason: String,
    val deviceId: String? = null,
)

@Serializable
data class CreateAppealRequestDto(
    val actionType: String,
    val targetType: String,
    val targetId: String? = null,
    val relatedReportId: String? = null,
    val reason: String,
)

@Serializable
data class AppealDto(
    val appealId: String,
    val actionType: String,
    val targetType: String,
    val targetId: String? = null,
    val relatedReportId: String? = null,
    val status: String,
    val userReason: String,
    val adminNote: String? = null,
    val createdAt: String,
    val updatedAt: String,
    val reviewedAt: String? = null,
)

@Serializable
data class AppealListDto(
    val appeals: List<AppealDto>,
)
