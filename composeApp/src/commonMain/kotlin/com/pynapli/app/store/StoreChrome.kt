package com.pynapli.app.store

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pynapli.app.design.PynapliColors
import com.pynapli.app.design.PynapliHeaderTokens
import com.pynapli.app.design.PynapliScreenHeader
import com.pynapli.app.design.PynapliShape
import com.pynapli.app.design.handCursor
import com.pynapli.app.design.icons.Icons
import com.pynapli.app.design.icons.filled.Check
import com.pynapli.app.design.icons.filled.Close
import com.pynapli.app.design.icons.filled.Link
import com.pynapli.app.design.icons.filled.Refresh
import com.pynapli.app.design.icons.filled.ShoppingBag
import com.pynapli.app.design.icons.filled.Smartphone
import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.OwnSubscriptionDto
import com.pynapli.shared.network.dto.OwnSubscriptionState
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionTier

@Composable
internal fun StoreHeader(
    entitlement: SubscriptionEntitlementDto?,
    isRestoringPurchases: Boolean,
    restoreEnabled: Boolean,
    onRestorePurchases: () -> Unit,
    showRestore: Boolean = true,
    onClose: (() -> Unit)? = null,
) {
    PynapliScreenHeader(
        leading = { StoreIconBadge() },
        title = "Store",
        subtitle = entitlement?.source.sourceLabel(),
        actions = {
            if (showRestore) {
                OutlinedButton(
                    onClick = onRestorePurchases,
                    enabled = restoreEnabled,
                    modifier = Modifier.handCursor(enabled = restoreEnabled),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (isRestoringPurchases) "Restoring" else "Restore")
                }
            }
            onClose?.let { close ->
                IconButton(
                    onClick = close,
                    modifier = Modifier.testTag(StoreTestTags.CLOSE).handCursor(),
                ) {
                    Icon(imageVector = Icons.Filled.Close, contentDescription = "Close Store")
                }
            }
        },
    )
}

/**
 * Read-only Store explainer (WEB_PWA_GAMEPLAN.md W5.3, founder-locked): the web shows
 * plans and balances but purchases live in the mobile app; entitlements are
 * server-validated so they stay in sync everywhere automatically.
 */
@Composable
internal fun StoreManageOnMobileRow() {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.SurfaceRaised)
                .border(1.dp, PynapliColors.Border, PynapliShape.CardShape)
                .padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier =
                Modifier
                    .size(32.dp)
                    .clip(PynapliShape.CardShape)
                    .background(PynapliColors.Accent.copy(alpha = 0.10f))
                    .border(1.dp, PynapliColors.Accent.copy(alpha = 0.22f), PynapliShape.CardShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Smartphone,
                contentDescription = null,
                tint = PynapliColors.Accent,
                modifier = Modifier.size(16.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "Purchases live in the mobile app",
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Your plan and balances stay in sync here. To upgrade or add boosts, open Pynapli on your phone.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun StoreIconBadge() {
    Box(
        modifier =
            Modifier
                .size(PynapliHeaderTokens.AvatarSize)
                .clip(CircleShape)
                .background(PynapliColors.SurfaceRaised),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.ShoppingBag,
            contentDescription = null,
            tint = PynapliColors.Accent,
            modifier = Modifier.size(23.dp),
        )
    }
}

@Composable
internal fun CurrentPlanRow(
    entitlement: SubscriptionEntitlementDto?,
    onManageSubscription: () -> Unit = {},
    partnerLink: StorePartnerLink = StorePartnerLink.Unknown,
    // SUB-0: the viewer's own store subscription that hasn't ended (server), and a checkout not yet
    // confirmed by a load.
    ownSubscription: OwnSubscriptionDto? = null,
    subscriptionPurchasePending: Boolean = false,
) {
    val paid = entitlement != null && entitlement.tier != SubscriptionTier.FREE
    val ownPaid = paid && entitlement?.source == EntitlementSource.OWN_SUBSCRIPTION
    val hasOwn = ownPaid || ownSubscription != null
    val renewal = currentPlanRenewalLine(entitlement, ownSubscription)
    val notes =
        currentPlanNotes(
            entitlement = entitlement,
            ownSubscription = ownSubscription,
            subscriptionPurchasePending = subscriptionPurchasePending,
        )
    // SUB-0: a checkout still being confirmed always has something to tap (the store's own page).
    val confirmingPurchase = !hasOwn && PURCHASE_CONFIRMING_LINE in notes
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(PynapliShape.CardShape)
                    .background(PynapliColors.SurfaceRaised)
                    .border(
                        width = 1.dp,
                        color = PynapliColors.Border,
                        shape = PynapliShape.CardShape,
                    ).padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entitlement?.displayName ?: "Pynapli Free",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = currentPlanCoverageLine(entitlement, partnerLink),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = (entitlement?.tier ?: SubscriptionTier.FREE).tierLabel(),
                color = PynapliColors.Accent,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
        renewal?.let { line ->
            Text(
                text = line,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        notes.forEach { line ->
            Text(
                text = line,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (hasOwn) {
            TextButton(onClick = onManageSubscription, modifier = Modifier.handCursor()) {
                Text("Manage or cancel subscription")
            }
        } else if (confirmingPurchase) {
            TextButton(
                onClick = onManageSubscription,
                modifier = Modifier.handCursor().testTag(StoreTestTags.CONFIRMING_PURCHASE_MANAGE),
            ) {
                Text(CHECK_PURCHASE_IN_PLAY_LABEL)
            }
        }
    }
}

/**
 * The date line under the current-plan card: when a partner's plan renews, when an own subscription
 * renews (or, during a payment problem, that it ends unless the payment is fixed), when anything else
 * ends. Null for a promo/admin plan (its note says it) or when there is no date.
 */
internal fun currentPlanRenewalLine(
    entitlement: SubscriptionEntitlementDto?,
    ownSubscription: OwnSubscriptionDto?,
): String? {
    val paid = entitlement != null && entitlement.tier != SubscriptionTier.FREE
    val includedGrant = paid && (entitlement?.source == EntitlementSource.PROMO || entitlement?.source == EntitlementSource.ADMIN)
    if (includedGrant) return null
    val date = entitlement?.endsAt?.storeDateLabel() ?: return null
    return when (entitlement?.source) {
        EntitlementSource.LINKED_PARTNER_BENEFIT -> "Through your partner's plan · renews $date"
        EntitlementSource.OWN_SUBSCRIPTION ->
            // SUB-0: in grace Google retries the charge; it only renews if the payment is fixed.
            if (ownSubscription?.state == OwnSubscriptionState.PAYMENT_ISSUE) {
                "Ends $date unless your payment is fixed"
            } else {
                "Renews $date unless cancelled"
            }
        else -> "Ends $date"
    }
}

/**
 * SUB-0: the short lines under the current-plan card: a payment problem or a paused/pending plan,
 * who manages a partner-covered plan (and that an own subscription is now redundant), where a
 * promo/admin plan comes from, and a checkout still being confirmed.
 */
internal fun currentPlanNotes(
    entitlement: SubscriptionEntitlementDto?,
    ownSubscription: OwnSubscriptionDto?,
    subscriptionPurchasePending: Boolean,
): List<String> {
    val paid = entitlement != null && entitlement.tier != SubscriptionTier.FREE
    val source = entitlement?.source
    val ownPaid = paid && source == EntitlementSource.OWN_SUBSCRIPTION
    return buildList {
        when (ownSubscription?.state) {
            OwnSubscriptionState.PAYMENT_ISSUE -> add(PAYMENT_ISSUE_LINE)
            OwnSubscriptionState.PENDING -> if (!ownPaid) add(OWN_SUBSCRIPTION_PENDING_LINE)
        }
        when {
            paid && source == EntitlementSource.LINKED_PARTNER_BENEFIT ->
                add(if (ownSubscription != null) PARTNER_COVERS_OWN_SUBSCRIPTION_LINE else PARTNER_MANAGES_PLAN_LINE)
            paid && (source == EntitlementSource.PROMO || source == EntitlementSource.ADMIN) -> {
                add(includedPlanLine(entitlement?.endsAt?.storeDateLabel()))
                if (ownSubscription != null) add(INCLUDED_PLAN_OWN_SUBSCRIPTION_LINE)
            }
            !paid && ownSubscription == null && subscriptionPurchasePending -> add(PURCHASE_CONFIRMING_LINE)
        }
    }
}

internal fun includedPlanLine(endDate: String?): String =
    if (endDate == null) "Your plan is included with your account." else "Your plan is included with your account until $endDate."

@Composable
internal fun StoreSectionTitle(
    title: String,
    subtitle: String,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = subtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun StoreMessageRow(
    message: String?,
    error: String?,
    // SUB-0: shown next to an error the platform's subscription page resolves (a refused checkout).
    onManageSubscription: (() -> Unit)? = null,
) {
    val text = error ?: message ?: return
    val color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp)
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.SurfaceRaised)
                .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = text,
            color = color,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (error != null && onManageSubscription != null) {
            TextButton(
                onClick = onManageSubscription,
                modifier = Modifier.handCursor().testTag(StoreTestTags.ERROR_MANAGE_SUBSCRIPTIONS),
            ) {
                Text(MANAGE_IN_PLAY_LABEL)
            }
        }
    }
}

@Composable
internal fun StoreFeatureRow(label: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(17.dp),
        )
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Linked-partner benefit callout (handoff `StoreScreen`): the core Pynapli differentiator, one paid
 * plan covers an active linked partner, so it leads the plans section and is the first thing a
 * paywall lands on. Wording comes from [storePartnerBenefitCopy] (linked, covered, solo).
 * Accent link-icon disc + headline + supporting line, on the shared raised-card treatment.
 */
@Composable
internal fun StoreLinkedPartnerBenefitRow(copy: StorePartnerBenefitCopy) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(PynapliShape.CardShape)
                .background(PynapliColors.Accent.copy(alpha = 0.06f))
                .border(1.dp, PynapliColors.Accent.copy(alpha = 0.40f), PynapliShape.CardShape)
                .padding(14.dp)
                .testTag(StoreTestTags.PARTNER_BENEFIT),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier =
                Modifier
                    .size(32.dp)
                    .clip(PynapliShape.CardShape)
                    .background(PynapliColors.Accent.copy(alpha = 0.10f))
                    .border(1.dp, PynapliColors.Accent.copy(alpha = 0.22f), PynapliShape.CardShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Link,
                contentDescription = null,
                tint = PynapliColors.Accent,
                modifier = Modifier.size(16.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = copy.headline,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = copy.supporting,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            copy.secondary?.let { line ->
                Text(
                    text = line,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

private fun String?.sourceLabel(): String =
    when (this) {
        EntitlementSource.OWN_SUBSCRIPTION -> "Paid subscription active"
        EntitlementSource.LINKED_PARTNER_BENEFIT -> "Linked partner benefit active"
        EntitlementSource.PROMO -> "Promo entitlement active"
        EntitlementSource.ADMIN -> "Admin entitlement active"
        else -> "Free plan active"
    }

private fun String.tierLabel(): String =
    when (this) {
        SubscriptionTier.FREE -> "Free"
        SubscriptionTier.SOCIAL -> "Social"
        SubscriptionTier.SELECT -> "Select"
        else -> this
    }

// SUB-0: a partner-covered member can't change the plan here; the subscriber does.
internal const val PARTNER_MANAGES_PLAN_LINE = "Your partner manages your plan."

// SUB-0: covered by a partner while paying for their own subscription too: say it, and how to stop.
internal const val PARTNER_COVERS_OWN_SUBSCRIPTION_LINE = "Your partner's plan already covers you. You can cancel your own in Google Play."
internal const val INCLUDED_PLAN_OWN_SUBSCRIPTION_LINE = "Your own subscription is separate. You can cancel it in Google Play."
internal const val PAYMENT_ISSUE_LINE = "There's a problem with your payment. Fix it in Google Play."
internal const val OWN_SUBSCRIPTION_PENDING_LINE = "Your subscription isn't active yet, or is paused. Check it in Google Play."
internal const val PURCHASE_CONFIRMING_LINE = "We're confirming your purchase. This can take a few minutes."
internal const val CHECK_PURCHASE_IN_PLAY_LABEL = "Check it in Google Play"

internal object StoreTestTags {
    const val LIST = "store-list"
    const val PAYWALL_SHEET = "store-paywall-sheet"
    const val CLOSE = "store-close"
    const val PARTNER_BENEFIT = "store-partner-benefit"
    const val CONFIRMING_PURCHASE_MANAGE = "store-confirming-purchase-manage"
    const val ERROR_MANAGE_SUBSCRIPTIONS = "store-error-manage-subscriptions"
}
