package com.pynapli.server.verification

import kotlinx.serialization.Serializable

@Serializable
data class AdminPhotoVerificationQueueDto(
    val items: List<AdminPhotoVerificationItemDto>,
    val nextCursor: String? = null,
)

/**
 * One selfie waiting for review. [selfieUrl] and [profilePhotoUrls] are short-lived signed URLs for
 * the reviewer only; compare the selfie's pose with [instruction] and its face with the profile photos.
 */
@Serializable
data class AdminPhotoVerificationItemDto(
    val verificationId: String,
    val userId: String,
    val displayName: String? = null,
    val poseKey: String,
    val instruction: String,
    val submittedAt: String,
    val faceCount: Int? = null,
    val selfieUrl: String? = null,
    val profilePhotoUrls: List<String> = emptyList(),
    // RT-3 (red team C3): the declared gender key (null when none), so a man verifying a "woman" profile
    // stands out; the linked partner's selfie and photos (a partner who verified with the same face shows
    // here; the selfie is null once purged after its retention); and whether another account shares a
    // signup device with this one (yes/no only).
    val declaredGender: String? = null,
    val partnerUserId: String? = null,
    val partnerSelfieUrl: String? = null,
    val partnerProfilePhotoUrls: List<String> = emptyList(),
    val sharesDeviceWithOtherAccount: Boolean = false,
)

@Serializable
data class AdminPhotoVerificationDecisionRequestDto(
    // Required to reject or revoke (the user sees it); optional note when approving.
    val reason: String? = null,
)

@Serializable
data class AdminPhotoVerificationDecisionDto(
    val userId: String,
    val status: String,
    val decidedAt: String,
    // Null only when revoking a verification that no recorded attempt approved (e.g. set by support).
    val verificationId: String? = null,
)
