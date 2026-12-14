package com.pynapli.server.plugins

import io.ktor.http.HttpStatusCode

internal fun accountLifecycleStatusFor(code: String): HttpStatusCode =
    when (code) {
        "ACCOUNT_ALREADY_DELETED" -> HttpStatusCode.Conflict
        "INVALID_ACCOUNT_DELETE_CONFIRMATION" -> HttpStatusCode.BadRequest
        "EXPORT_NOT_FOUND" -> HttpStatusCode.NotFound
        // SEC-1 review: DATA_EXPORT is charged in the service, after the step-up.
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        else -> HttpStatusCode.BadRequest
    }

internal fun profileStatusFor(code: String): HttpStatusCode =
    when (code) {
        "PROFILE_NOT_FOUND" -> HttpStatusCode.NotFound
        "AGE_VERIFICATION_REQUIRED" -> HttpStatusCode.Forbidden
        // S2-4c gender lock: the one in-app change is used; only support can change it now.
        "GENDER_CHANGE_LOCKED" -> HttpStatusCode.Conflict
        "BIRTHDATE_LOCKED", "BIRTHDATE_CHANGE_COOLDOWN" -> HttpStatusCode.Conflict
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "INVALID_DISPLAY_NAME",
        "DISPLAY_NAME_RESERVED",
        "DISPLAY_NAME_INVALID_CHARACTERS",
        "INVALID_BIRTHDATE",
        "AGE_RESTRICTED",
        "INVALID_DISCOVERY_STYLE",
        "INVALID_PROFILE_FIELD",
        "INVALID_GENDER",
        "INVALID_ORIENTATION",
        "INVALID_BIO",
        "INVALID_NEIGHBORHOOD",
        "INVALID_PROFILE_TAG",
        "BIO_REJECTED",
        "INVALID_PARTNER_VISIBILITY",
        "INVALID_GRID_MESSAGE_POLICY",
        "INVALID_LOOKING_FOR",
        "INVALID_LIKES_FROM",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun profileLinkStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RISK_RESTRICTED" -> HttpStatusCode.Forbidden
        "PROFILE_LINK_INVITE_NOT_FOUND",
        "PROFILE_LINK_NOT_FOUND",
        "PROFILE_LINK_TARGET_NOT_FOUND",
        -> HttpStatusCode.NotFound
        "PROFILE_LINK_SELF_FORBIDDEN",
        "PROFILE_LINK_BLOCKED",
        "PROFILE_LINK_ALREADY_LINKED",
        // RT-1 (R6): every target-dependent invite refusal, one status.
        "LINK_INVITE_NOT_AVAILABLE",
        // RT-3 (R3, C1): every inviter-dependent accept refusal, one status; the caller's own missing items.
        "LINK_ACCEPT_NOT_AVAILABLE",
        "PROFILE_LINK_PHOTO_REQUIRED",
        "PROFILE_LINK_GENDER_REQUIRED",
        -> HttpStatusCode.Forbidden
        "PROFILE_LINK_INVITE_EXISTS" -> HttpStatusCode.Conflict
        "PROFILE_LINK_COOLDOWN",
        // SEC-5 (#43): the requester's own pending-invite cap and daily budget.
        "PROFILE_LINK_PENDING_LIMIT",
        "RATE_LIMITED",
        -> HttpStatusCode.TooManyRequests
        "INVALID_PROFILE_LINK_TARGET" -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun gridStatusFor(code: String): HttpStatusCode =
    when (code) {
        "LOCATION_REQUIRED" -> HttpStatusCode.BadRequest
        "ENTITLEMENT_REQUIRED",
        "AGE_VERIFICATION_REQUIRED",
        -> HttpStatusCode.Forbidden
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "INVALID_GRID_FILTER" -> HttpStatusCode.BadRequest
        "INVALID_GRID_CURSOR" -> HttpStatusCode.BadRequest
        "INVALID_BROWSE_TOKEN" -> HttpStatusCode.BadRequest
        // Favorites share the Grid's exception type.
        "PROFILE_NOT_FOUND" -> HttpStatusCode.NotFound
        "FAVORITES_LIMIT_REACHED" -> HttpStatusCode.Conflict
        "INVALID_FAVORITE" -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

/** Saved filters, both surfaces (Grid and Swipe share one code set). */
internal fun savedFilterStatusFor(code: String): HttpStatusCode =
    when (code) {
        "ENTITLEMENT_REQUIRED",
        "AGE_VERIFICATION_REQUIRED",
        -> HttpStatusCode.Forbidden
        "SAVED_FILTER_NAME_TAKEN" -> HttpStatusCode.Conflict
        "SAVED_FILTER_LIMIT_REACHED" -> HttpStatusCode.Conflict
        "INVALID_SAVED_FILTER_NAME" -> HttpStatusCode.BadRequest
        "INVALID_SAVED_FILTER_PAYLOAD" -> HttpStatusCode.BadRequest
        "INVALID_SAVED_FILTER_ID" -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun travelLocationStatusFor(code: String): HttpStatusCode =
    when (code) {
        "ENTITLEMENT_REQUIRED",
        "AGE_VERIFICATION_REQUIRED",
        "TRAVEL_REGION_UNAVAILABLE",
        "RISK_RESTRICTED",
        -> HttpStatusCode.Forbidden
        "TRAVEL_PREVIEW_RATE_LIMITED",
        "TRAVEL_SWITCH_LIMITED",
        "TRAVEL_BROWSE_LIMITED",
        "RATE_LIMITED",
        -> HttpStatusCode.TooManyRequests
        "TRIP_OVERLAPS",
        "TRIP_LIMIT_REACHED",
        -> HttpStatusCode.Conflict
        "TRIP_NOT_FOUND" -> HttpStatusCode.NotFound
        // G3-F map picker search: an id no provider knows, a malformed id or session token.
        "PLACE_NOT_FOUND" -> HttpStatusCode.NotFound
        "INVALID_PLACE_ID",
        "INVALID_PLACES_SESSION",
        -> HttpStatusCode.BadRequest
        "INVALID_TRAVEL_CITY",
        "INVALID_TRAVEL_REGION",
        "INVALID_TRAVEL_COUNTRY",
        "INVALID_TRAVEL_COORDINATES",
        "INVALID_TRAVEL_SEARCH_QUERY",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun tonightSessionStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RISK_RESTRICTED" -> HttpStatusCode.Forbidden
        "AGE_VERIFICATION_REQUIRED",
        "ENTITLEMENT_REQUIRED",
        -> HttpStatusCode.Forbidden
        "INVALID_TONIGHT_FILTER",
        "INVALID_TONIGHT_MODE",
        "INVALID_TONIGHT_INTENT",
        "INVALID_TONIGHT_HOST_MODE",
        "INVALID_TONIGHT_DURATION",
        "INVALID_TONIGHT_PRECISION",
        "INVALID_TONIGHT_START_TIME",
        "INVALID_TONIGHT_LOOKING_FOR",
        "TONIGHT_NOTE_TOO_LONG",
        "TONIGHT_INVALID_PHOTO",
        "TONIGHT_NO_LINKED_PARTNER",
        -> HttpStatusCode.BadRequest
        "TONIGHT_ALREADY_ACTIVE",
        "TONIGHT_PARTNER_ALREADY_ACTIVE",
        "TONIGHT_NOT_PENDING",
        -> HttpStatusCode.Conflict
        "TONIGHT_WEEKLY_LIMIT_REACHED",
        "TONIGHT_PHOTO_VERIFICATION_REQUIRED",
        "TONIGHT_NOT_PARTICIPANT",
        -> HttpStatusCode.Forbidden
        "TONIGHT_SESSION_NOT_FOUND" -> HttpStatusCode.NotFound
        // Tonight venues (T4a).
        "TONIGHT_VENUE_NOT_FOUND" -> HttpStatusCode.NotFound
        "INVALID_TONIGHT_VENUE_SUGGESTION" -> HttpStatusCode.BadRequest
        // Tonight venue check-in (T4b).
        "TONIGHT_CHECK_IN_VERIFICATION_REQUIRED" -> HttpStatusCode.Forbidden
        "TONIGHT_VENUE_TOO_FAR",
        "INVALID_TONIGHT_CHECK_IN_DELAY",
        -> HttpStatusCode.BadRequest
        "TONIGHT_CHECK_IN_UNAVAILABLE",
        "TONIGHT_CHECK_IN_LOCATION_STALE",
        "TONIGHT_CHECK_IN_ALREADY_ACTIVE",
        "TONIGHT_CHECK_IN_NO_LIVE_SESSION",
        -> HttpStatusCode.Conflict
        "TONIGHT_CHECK_IN_NOT_FOUND" -> HttpStatusCode.NotFound
        "RATE_LIMITED",
        "TONIGHT_CHECK_IN_COOLDOWN",
        -> HttpStatusCode.TooManyRequests
        else -> HttpStatusCode.BadRequest
    }

internal fun psyncStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RISK_RESTRICTED" -> HttpStatusCode.Forbidden
        "PSYNC_NO_LINKED_PARTNER",
        "INVALID_PSYNC_DECK_SIZE",
        "PSYNC_INVALID_ACTION",
        "INVALID_PSYNC_FILTER",
        -> HttpStatusCode.BadRequest
        "PSYNC_SESSION_ALREADY_ACTIVE",
        "PSYNC_INVALID_STATE",
        "PSYNC_DECK_EMPTY",
        "PSYNC_LOCATION_CHANGED",
        -> HttpStatusCode.Conflict
        "PSYNC_NUDGE_COOLDOWN",
        "RATE_LIMITED",
        -> HttpStatusCode.TooManyRequests
        "PSYNC_NOT_PARTICIPANT",
        "PSYNC_DECK_SIZE_NOT_ALLOWED",
        "PSYNC_DISTANCE_NOT_ALLOWED",
        "AGE_VERIFICATION_REQUIRED",
        "PSYNC_SESSION_LIMIT_REACHED",
        "PSYNC_TRAVEL_NOT_ALLOWED",
        "PSYNC_PARTNER_AGE_VERIFICATION_REQUIRED",
        "PINEAPPLE_LIKE_INVENTORY_REQUIRED",
        -> HttpStatusCode.Forbidden
        "PSYNC_SESSION_NOT_FOUND",
        "PSYNC_INVALID_CARD",
        -> HttpStatusCode.NotFound
        else -> HttpStatusCode.BadRequest
    }

internal fun activityStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "RISK_RESTRICTED" -> HttpStatusCode.Forbidden
        "ALBUM_REQUEST_NOT_FOUND",
        "ACTIVITY_EVENT_NOT_FOUND",
        -> HttpStatusCode.NotFound
        "FLIRT_NOT_ALLOWED",
        "ALBUM_REQUEST_NOT_ALLOWED",
        "DESTINATION_SELECT_REQUIRED",
        -> HttpStatusCode.Forbidden
        "INVALID_FLIRT_TARGET",
        "INVALID_ALBUM_REQUEST_TARGET",
        "INVALID_ACTIVITY_TAB",
        "INVALID_ACTIVITY_CURSOR",
        "INVALID_ACTIVITY_SEEN_THROUGH",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun messagingStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "RISK_RESTRICTED",
        "ENTITLEMENT_REQUIRED",
        "DESTINATION_SELECT_REQUIRED",
        -> HttpStatusCode.Forbidden
        "CONVERSATION_NOT_FOUND",
        "MESSAGE_NOT_FOUND",
        "LINKED_PARTNER_NOT_FOUND",
        "PARTNER_INVITE_NOT_FOUND",
        "VIEW_ONCE_NOT_AVAILABLE",
        -> HttpStatusCode.NotFound
        // MC-VO: the caller already opened this view-once photo.
        "VIEW_ONCE_ALREADY_OPENED" -> HttpStatusCode.Gone
        "MESSAGING_NOT_ALLOWED" -> HttpStatusCode.Forbidden
        "MET_IN_PERSON_NOT_AVAILABLE" -> HttpStatusCode.Forbidden
        "MEDIA_NOT_AVAILABLE" -> HttpStatusCode.ServiceUnavailable
        "PARTNER_INVITE_ALREADY_SENT",
        "PARTNER_ALREADY_IN_CONVERSATION",
        "MEDIA_ALREADY_SENT",
        -> HttpStatusCode.Conflict
        "VIEW_ONCE_NO_CAPTION",
        "INVALID_MEDIA",
        "INVALID_MEDIA_CONTENT_TYPE",
        "INVALID_MEDIA_BYTE_SIZE",
        "MEDIA_FILE_TOO_LARGE",
        "INVALID_MEDIA_DIMENSIONS",
        "INVALID_ID",
        "INVALID_CONVERSATION_TARGET",
        "INVALID_CONVERSATION_ORIGIN",
        "INVALID_MESSAGE_CURSOR",
        "INVALID_CONVERSATION_CURSOR",
        "INVALID_MESSAGE_PAGE_LIMIT",
        "MESSAGE_BODY_EMPTY",
        "MESSAGE_BODY_TOO_LONG",
        "INVALID_IDEMPOTENCY_KEY",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun safetyStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "APPEAL_NOT_FOUND",
        "APPEAL_REPORT_NOT_FOUND",
        -> HttpStatusCode.NotFound
        "APPEAL_ALREADY_OPEN" -> HttpStatusCode.Conflict
        "CONTACT_BLOCK_LIMIT_REACHED" -> HttpStatusCode.Conflict
        // Safety check-in (TRUST_AND_SAFETY_SPEC "Safety check-in").
        "SAFETY_SHARE_NOT_FOUND" -> HttpStatusCode.NotFound
        "SAFETY_SHARE_ALREADY_ACTIVE" -> HttpStatusCode.Conflict
        "APPEAL_TARGET_NOT_APPEALABLE" -> HttpStatusCode.Forbidden
        "BLOCK_SELF_FORBIDDEN",
        "REPORT_SELF_FORBIDDEN",
        -> HttpStatusCode.Forbidden
        // SEC-5 (#45): a malformed blocks / hidden-profiles page cursor.
        "INVALID_CURSOR" -> HttpStatusCode.BadRequest
        "INVALID_APPEAL_ID",
        "INVALID_APPEAL_ACTION",
        "INVALID_APPEAL_TARGET",
        "INVALID_APPEAL_REPORT",
        "APPEAL_TARGET_REQUIRED",
        "APPEAL_REASON_REQUIRED",
        "APPEAL_REASON_TOO_LONG",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun swipeStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "RISK_RESTRICTED",
        "ENTITLEMENT_REQUIRED",
        "AGE_VERIFICATION_REQUIRED",
        "INTRO_NOTE_INVENTORY_REQUIRED",
        "PINEAPPLE_LIKE_INVENTORY_REQUIRED",
        "DESTINATION_SELECT_REQUIRED",
        -> HttpStatusCode.Forbidden
        "PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED" -> HttpStatusCode.Conflict
        "PINEAPPLE_LIKE_NOTE_TOO_LONG" -> HttpStatusCode.BadRequest
        "LOCATION_REQUIRED" -> HttpStatusCode.BadRequest
        "LIKE_BACK_NOT_AVAILABLE" -> HttpStatusCode.Conflict
        // S2-6a: not 429, which clients treat as "retry later" and would keep the like queued.
        "OUT_OF_LIKES" -> HttpStatusCode.Conflict
        "SWIPE_CARD_ALREADY_USED" -> HttpStatusCode.Conflict
        "MATCH_NOT_FOUND" -> HttpStatusCode.NotFound
        "INVALID_SWIPE_TARGET",
        "INVALID_SWIPE_ACTION",
        "INVALID_SWIPE_ACTION_ID",
        "INVALID_SWIPE_FILTER",
        "INVALID_SWIPE_DECK_SESSION",
        "STALE_SWIPE_DECK_SESSION",
        "INVALID_SWIPE_CARD_TOKEN",
        "INVALID_SWIPE_CURSOR",
        "INVALID_BROWSE_TOKEN",
        "INTRO_NOTE_EMPTY",
        "INTRO_NOTE_TOO_LONG",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun notificationStatusFor(code: String): HttpStatusCode =
    when (code) {
        "NOTIFICATION_PREFERENCES_NOT_FOUND" -> HttpStatusCode.NotFound
        "INVALID_NOTIFICATION_DETAIL_LEVEL",
        "INVALID_PUSH_PLATFORM",
        "INVALID_PUSH_TOKEN",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun subscriptionStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "RTDN_UNAUTHENTICATED" -> HttpStatusCode.Unauthorized
        "RTDN_FORBIDDEN" -> HttpStatusCode.Forbidden
        "RTDN_VERIFICATION_UNAVAILABLE" -> HttpStatusCode.ServiceUnavailable
        "ADMIN_UNAUTHENTICATED" -> HttpStatusCode.Unauthorized
        "ADMIN_FORBIDDEN" -> HttpStatusCode.Forbidden
        "DEV_STORE_PURCHASES_DISABLED" -> HttpStatusCode.Forbidden
        "ENTITLEMENT_NOT_FOUND" -> HttpStatusCode.NotFound
        "BOOST_INVENTORY_REQUIRED" -> HttpStatusCode.Forbidden
        "BOOST_NOT_FOUND" -> HttpStatusCode.NotFound
        "RISK_RESTRICTED" -> HttpStatusCode.Forbidden
        "PURCHASE_ALREADY_LINKED" -> HttpStatusCode.Conflict
        "PURCHASE_ACCOUNT_MISMATCH" -> HttpStatusCode.Conflict
        "INVALID_SUBSCRIPTION_PRODUCT",
        "INVALID_STORE_PRODUCT",
        "INVALID_PURCHASE_TOKEN",
        "INVALID_PURCHASE_PACKAGE",
        "INVALID_ENTITLEMENT_USER",
        "INVALID_ENTITLEMENT_TIER",
        "INVALID_ENTITLEMENT_SOURCE",
        "INVALID_ENTITLEMENT_PERIOD",
        "ADMIN_REASON_REQUIRED",
        "INVALID_RTDN_MESSAGE",
        "INVALID_ADMIN_ACTOR",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun moderationStatusFor(code: String): HttpStatusCode =
    when (code) {
        "ADMIN_UNAUTHENTICATED" -> HttpStatusCode.Unauthorized
        "ADMIN_FORBIDDEN",
        "ADMIN_ROLE_REQUIRED",
        "ADMIN_MFA_REQUIRED",
        "ADMIN_MFA_CODE_REUSED",
        -> HttpStatusCode.Forbidden
        // SEC-2: five wrong admin codes in 15 minutes lock the actor; the attempt store being down
        // refuses (fail closed) in production-like environments.
        "ADMIN_MFA_LOCKED" -> HttpStatusCode.TooManyRequests
        "ADMIN_MFA_UNAVAILABLE" -> HttpStatusCode.ServiceUnavailable
        "MESSAGE_REVIEW_NOT_FOUND",
        "REPORT_REVIEW_NOT_FOUND",
        "RISK_REVIEW_NOT_FOUND",
        "APPEAL_REVIEW_NOT_FOUND",
        "USER_NOT_FOUND",
        -> HttpStatusCode.NotFound
        "MEDIA_REVIEW_NOT_FOUND" -> HttpStatusCode.NotFound
        // Tonight venue review (T4a).
        "TONIGHT_VENUE_NOT_FOUND",
        "TONIGHT_VENUE_SUGGESTION_NOT_FOUND",
        -> HttpStatusCode.NotFound
        "TONIGHT_VENUE_STATE_CONFLICT",
        "TONIGHT_VENUE_SUGGESTION_NOT_PENDING",
        -> HttpStatusCode.Conflict
        "INVALID_TONIGHT_VENUE",
        "INVALID_TONIGHT_VENUE_STATUS",
        "TONIGHT_VENUE_PUBLIC_BUSINESS_REQUIRED",
        -> HttpStatusCode.BadRequest
        "MET_IN_PERSON_CONFIRMATION_NOT_FOUND" -> HttpStatusCode.NotFound
        "MET_IN_PERSON_VOIDED_WITH_VOUCHER" -> HttpStatusCode.Conflict
        "MET_IN_PERSON_KEY_MISMATCH" -> HttpStatusCode.ServiceUnavailable
        "MEDIA_REVIEW_NOT_PENDING" -> HttpStatusCode.Conflict
        "INVALID_REVIEW_CURSOR" -> HttpStatusCode.BadRequest
        "INVALID_ID",
        "INVALID_USER_ID",
        "INVALID_ADMIN_ACTOR",
        "MODERATION_REASON_REQUIRED",
        "MODERATION_REASON_TOO_LONG",
        "INVALID_REVIEW_LIMIT",
        "INVALID_REPORT_REVIEW_STATUS",
        "INVALID_REPORT_LANE",
        "INVALID_APPEAL_REVIEW_STATUS",
        "INVALID_APPEAL_OUTCOME",
        "APPEAL_ADMIN_NOTE_TOO_LONG",
        "INVALID_RISK_TIER",
        "INVALID_RISK_TIER_FILTER",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun verificationStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "INVALID_CALLBACK_SIGNATURE" -> HttpStatusCode.Unauthorized
        "PHOTO_VERIFICATION_COOLDOWN" -> HttpStatusCode.TooManyRequests
        "PHOTO_VERIFICATION_ALREADY_VERIFIED" -> HttpStatusCode.Conflict
        "PHOTO_VERIFICATION_PENDING" -> HttpStatusCode.Conflict
        "COUPLE_VERIFICATION_NOT_LINKED" -> HttpStatusCode.Conflict
        "PHOTO_VERIFICATION_CHALLENGE_EXPIRED" -> HttpStatusCode.Conflict
        "PHOTO_VERIFICATION_NOT_PENDING" -> HttpStatusCode.Conflict
        "PHOTO_VERIFICATION_NOT_VERIFIED" -> HttpStatusCode.Conflict
        "PHOTO_VERIFICATION_CHALLENGE_NOT_FOUND" -> HttpStatusCode.NotFound
        "PHOTO_VERIFICATION_SELFIE_NOT_FOUND" -> HttpStatusCode.NotFound
        "INVALID_PHOTO_VERIFICATION_SELFIE" -> HttpStatusCode.BadRequest
        "INVALID_PHOTO_VERIFICATION_QUERY" -> HttpStatusCode.BadRequest
        "PHOTO_VERIFICATION_REASON_REQUIRED" -> HttpStatusCode.BadRequest
        "PROFILE_NOT_FOUND",
        "VERIFICATION_NOT_FOUND",
        -> HttpStatusCode.NotFound
        "AGE_RESTRICTED",
        "BIRTHDATE_REQUIRED",
        "ADULT_CONFIRMATION_REQUIRED",
        "INVALID_VERIFICATION_METHOD",
        "ENHANCED_VERIFICATION_REQUIRED",
        "INVALID_VERIFICATION_STATUS",
        "INVALID_VERIFICATION_ID",
        "INVALID_VERIFICATION_CALLBACK",
        "VERIFICATION_REASON_TOO_LONG",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }

internal fun mediaStatusFor(code: String): HttpStatusCode =
    when (code) {
        "RATE_LIMITED" -> HttpStatusCode.TooManyRequests
        "MEDIA_UPLOAD_ALREADY_COMPLETED" -> HttpStatusCode.Conflict
        // SEC-3: the local create-only PUT (GCS answers 412 itself). Both signers list
        // x-goog-if-generation-match: 0 in uploadHeaders, so the client treats either 412 as stored.
        "MEDIA_UPLOAD_ALREADY_STORED" -> HttpStatusCode.PreconditionFailed
        // SEC-3: an unsigned/expired local media URL, or a PUT that doesn't match its signature.
        "MEDIA_URL_NOT_AUTHORIZED" -> HttpStatusCode.Forbidden
        // SEC-3: storage couldn't be read or written for the content check; the client retries.
        "MEDIA_PROCESSING_UNAVAILABLE" -> HttpStatusCode.ServiceUnavailable
        "MEDIA_ASSET_NOT_FOUND",
        "MEDIA_UPLOAD_NOT_FOUND",
        "MEDIA_ALBUM_NOT_FOUND",
        "MEDIA_GRANT_NOT_FOUND",
        "ALBUM_REQUEST_NOT_FOUND",
        -> HttpStatusCode.NotFound
        "INVALID_ID",
        "INVALID_ALBUM_REQUEST_TARGET",
        "INVALID_MEDIA_ALBUM_KIND",
        "INVALID_MEDIA_TYPE",
        "INVALID_MEDIA_CONTENT_TYPE",
        "INVALID_MEDIA_BYTE_SIZE",
        "MEDIA_FILE_TOO_LARGE",
        "INVALID_MEDIA_DIMENSIONS",
        "INVALID_MEDIA_SORT_ORDER",
        "MEDIA_ALBUM_PHOTO_CAP_EXCEEDED",
        "MEDIA_ALBUM_ORDER_MISMATCH",
        "INVALID_MEDIA_CONTENT",
        "UNSUPPORTED_MEDIA_FORMAT",
        "MEDIA_IMAGE_TOO_LARGE",
        -> HttpStatusCode.BadRequest
        else -> HttpStatusCode.BadRequest
    }
