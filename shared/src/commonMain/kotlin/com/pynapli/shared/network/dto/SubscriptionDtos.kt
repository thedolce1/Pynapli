package com.pynapli.shared.network.dto

import kotlinx.serialization.Serializable

object SubscriptionTier {
    const val FREE = "free"
    const val SOCIAL = "social"
    const val SELECT = "select"
}

object SubscriptionProductId {
    const val PLAY_SOCIAL_MONTHLY = "pynapli_social_monthly"
    const val PLAY_SELECT_MONTHLY = "pynapli_select_monthly"
    const val BOOST_SINGLE = "pynapli_boost_1"
    const val PINEAPPLE_LIKES_FIVE = "pynapli_pineapple_likes_5"

    /**
     * Retired 2026-11-17 when Intro Notes became an optional note on a Pineapple Like. Never sold
     * again; kept only so a purchase already made (or still pending) under it is still verified and
     * credited, as three Pineapple Likes.
     */
    const val LEGACY_INTRO_NOTES_THREE = "pynapli_intro_notes_3"
}

object PremiumInventoryType {
    const val BOOST = "boost"
    const val SUPER_BOOST = "super_boost"
    const val PINEAPPLE_LIKE = "pineapple_like"
    const val EXTRA_PICK = "extra_pick"
}

object EntitlementSource {
    const val FREE = "free"
    const val OWN_SUBSCRIPTION = "own_subscription"
    const val LINKED_PARTNER_BENEFIT = "linked_partner_benefit"
    const val PROMO = "promo"
    const val ADMIN = "admin"
}

@Serializable
data class SubscriptionEntitlementDto(
    val tier: String,
    val source: String,
    val displayName: String,
    val linkedPartnerIncluded: Boolean,
    val sourceSubscriptionId: String? = null,
    val sourceUserId: String? = null,
    val linkedPartnerUserId: String? = null,
    val startsAt: String? = null,
    val endsAt: String? = null,
)

@Serializable
data class SubscriptionInventoryResponseDto(
    val tiers: List<SubscriptionTierDto>,
    val premiumProducts: List<PremiumProductDto> = emptyList(),
    val balances: List<PremiumInventoryBalanceDto> = emptyList(),
    // When a Boost is running, when it ends (ISO-8601). Null when none is active.
    val activeBoostEndsAt: String? = null,
    // D3 (RT-5): covered by a linked partner's plan, but its included Pineapple Likes and Boost
    // haven't started yet. A flag only: never a date or a countdown.
    val includedAllowancePending: Boolean = false,
    // SEC-4: the caller's opaque Play account id (a server HMAC of their user id, no personal data).
    // The Android checkout passes it to BillingFlowParams.setObfuscatedAccountId; the server credits a
    // purchase only to the account whose id it carries.
    val playStoreObfuscatedAccountId: String? = null,
    // SUB-0: the caller's own store subscription (Google Play or the App Store) that hasn't ended:
    // active, in grace, on hold, paused or pending. Present even when it grants nothing right now
    // (on hold) or a partner's plan covers the caller, so the Store never sells a second, parallel
    // subscription. Null when there is none.
    val ownSubscription: OwnSubscriptionDto? = null,
)

object OwnSubscriptionState {
    // Paid and current.
    const val ACTIVE = "active"

    // The store couldn't take the payment (grace period or account hold): fix it in the store.
    const val PAYMENT_ISSUE = "payment_issue"

    // Not running yet or not right now (a pending payment, a pause, or a purchase still being verified).
    const val PENDING = "pending"
}

/** SUB-0: the caller's own subscription as the Store needs it: which plan, and a coarse state. */
@Serializable
data class OwnSubscriptionDto(
    val tier: String,
    // One of [OwnSubscriptionState].
    val state: String,
)

@Serializable
data class SubscriptionTierDto(
    val tier: String,
    val displayName: String,
    val monthlyPriceUsdCents: Int,
    val linkedPartnerIncluded: Boolean,
    val features: List<String>,
    val playStoreProductId: String? = null,
    val appStoreProductId: String? = null,
)

@Serializable
data class PremiumProductDto(
    val productId: String,
    val inventoryType: String,
    val displayName: String,
    val description: String,
    val priceUsdCents: Int,
    val quantity: Int,
    val features: List<String>,
    val playStoreProductId: String? = null,
    val appStoreProductId: String? = null,
)

@Serializable
data class PremiumInventoryBalanceDto(
    val inventoryType: String,
    val quantity: Int,
    val nextExpiresAt: String? = null,
)

object SubscriptionPurchaseSyncStatus {
    const val ACTIVE = "active"
    const val PENDING_VERIFICATION = "pending_verification"
    const val ALREADY_ACTIVE = "already_active"
}

@Serializable
data class SubmitPlayStoreSubscriptionPurchaseRequestDto(
    val productId: String,
    val purchaseToken: String,
    val packageName: String,
)

@Serializable
data class SubmitDevStorePurchaseRequestDto(
    val productId: String,
)

/** A one-time Google Play purchase (Boost, Pineapple Likes) to verify and credit. */
@Serializable
data class SubmitPlayStoreProductPurchaseRequestDto(
    val productId: String,
    val purchaseToken: String,
    val packageName: String,
)

@Serializable
data class StorePurchaseResponseDto(
    val status: String,
    val entitlement: SubscriptionEntitlementDto,
    val inventory: SubscriptionInventoryResponseDto,
)

@Serializable
data class SubscriptionPurchaseSyncResponseDto(
    val status: String,
    val entitlement: SubscriptionEntitlementDto,
)

@Serializable
data class BoostActivationDto(
    val activationId: String,
    val boostType: String,
    val startsAt: String,
    val endsAt: String,
    val alreadyActive: Boolean,
)

/**
 * What the booster received during one Boost (G3-B, MONETIZATION_SPEC "Boost result analytics"):
 * counts of distinct people only, never who. Views follow the Viewed Me rules; nothing the booster
 * sent is counted. Owner-only (GET /v1/boosts/latest/report, GET /v1/boosts/{id}/report).
 */
@Serializable
data class BoostReportDto(
    val activationId: String,
    val startsAt: String,
    val endsAt: String,
    // True while the Boost still runs: the counts are "so far". Frozen once it has ended.
    val active: Boolean,
    // The report has been shown on one of the booster's devices.
    val reportSeen: Boolean,
    val profileViews: Int,
    val sparks: Int,
    val likes: Int,
    val newConversations: Int,
)
