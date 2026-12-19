package com.pynapli.app.store

import com.pynapli.app.profilelink.ProfileLinkUi
import com.pynapli.app.profilelink.ProfileLinksUiState
import com.pynapli.shared.network.dto.EntitlementSource
import com.pynapli.shared.network.dto.OwnSubscriptionDto
import com.pynapli.shared.network.dto.OwnSubscriptionState
import com.pynapli.shared.network.dto.SubscriptionEntitlementDto
import com.pynapli.shared.network.dto.SubscriptionTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StorePartnerBenefitCopyTest {
    private val free =
        SubscriptionEntitlementDto(
            tier = SubscriptionTier.FREE,
            source = EntitlementSource.FREE,
            displayName = "Pynapli Free",
            linkedPartnerIncluded = false,
        )

    private val ownSelect =
        SubscriptionEntitlementDto(
            tier = SubscriptionTier.SELECT,
            source = EntitlementSource.OWN_SUBSCRIPTION,
            displayName = "Pynapli Select",
            linkedPartnerIncluded = true,
            sourceUserId = "viewer",
        )

    private val coveredByPartner =
        SubscriptionEntitlementDto(
            tier = SubscriptionTier.SOCIAL,
            source = EntitlementSource.LINKED_PARTNER_BENEFIT,
            displayName = "Pynapli Social",
            linkedPartnerIncluded = true,
            sourceUserId = "partner-1",
            linkedPartnerUserId = "partner-1",
        )

    // The server sets linkedPartnerIncluded on every paid entitlement, promo included, but a promo
    // grant never reaches a partner.
    private val promoSelect =
        SubscriptionEntitlementDto(
            tier = SubscriptionTier.SELECT,
            source = EntitlementSource.PROMO,
            displayName = "Pynapli Select",
            linkedPartnerIncluded = true,
            sourceUserId = "viewer",
        )

    private val linkedToSam = StorePartnerLink.Linked(partnerUserId = "partner-1", partnerDisplayName = "Sam")

    @Test
    fun freeAndUnlinkedLeadsWithTheBenefitAndStillSpeaksToSingles() {
        val copy = storePartnerBenefitCopy(free, StorePartnerLink.None)

        assertEquals(ONE_SUBSCRIPTION_HEADLINE, copy.headline)
        assertEquals("Link your partner and they get the same plan at no extra cost.", copy.supporting)
        assertEquals("Solo? Every plan works just as well for one.", copy.secondary)
    }

    @Test
    fun freeAndLinkedNamesThePartner() {
        val copy = storePartnerBenefitCopy(free, linkedToSam)

        assertEquals(ONE_SUBSCRIPTION_HEADLINE, copy.headline)
        assertEquals("Choose Social or Select and Sam gets the same plan at no extra cost while you're linked.", copy.supporting)
        assertNull(copy.secondary)
    }

    @Test
    fun aBlankOrLongPartnerNameStaysGeneric() {
        listOf(" ", null, "A display name far too long to fit").forEach { name ->
            val link = StorePartnerLink.Linked(partnerUserId = "partner-1", partnerDisplayName = name)

            assertEquals(
                "Choose Social or Select and your linked partner gets the same plan at no extra cost.",
                storePartnerBenefitCopy(free, link).supporting,
            )
            assertEquals("Your plan covers your partner too", storePartnerBenefitCopy(ownSelect, link).headline)
            assertEquals("Covers your linked partner too", currentPlanCoverageLine(ownSelect, link))
        }
    }

    @Test
    fun linksStillLoadingKeepTheCopyNeutral() {
        val copy = storePartnerBenefitCopy(free, StorePartnerLink.Unknown)

        assertEquals(ONE_SUBSCRIPTION_HEADLINE, copy.headline)
        assertEquals("Social and Select cover a linked partner at no extra cost.", copy.supporting)
        assertNull(copy.secondary)
    }

    @Test
    fun ownSubscriptionWithALinkedPartnerSaysItCoversThemNow() {
        val copy = storePartnerBenefitCopy(ownSelect, linkedToSam)

        assertEquals("Your plan covers you and Sam", copy.headline)
        assertEquals("Sam gets the same plan at no extra cost while you're linked.", copy.supporting)
        assertEquals("Covers Sam too", currentPlanCoverageLine(ownSelect, linkedToSam))
    }

    @Test
    fun ownSubscriptionWithoutALinkInvitesLinking() {
        val copy = storePartnerBenefitCopy(ownSelect, StorePartnerLink.None)

        assertEquals("Your plan can cover your partner too", copy.headline)
        assertEquals("Link your partner and they get the same plan at no extra cost.", copy.supporting)
        assertEquals("Link your partner to cover them too", currentPlanCoverageLine(ownSelect, StorePartnerLink.None))
    }

    @Test
    fun aViewerCoveredByTheirPartnerIsToldSo() {
        assertEquals("You're covered by Sam's plan", storePartnerBenefitCopy(coveredByPartner, linkedToSam).headline)
        assertEquals("Covered by Sam's plan", currentPlanCoverageLine(coveredByPartner, linkedToSam))

        // The name is used only when the subscriber is the partner linked now.
        val otherLink = StorePartnerLink.Linked(partnerUserId = "someone-else", partnerDisplayName = "Kim")
        assertEquals("You're covered by your partner's plan", storePartnerBenefitCopy(coveredByPartner, otherLink).headline)
        assertEquals("Covered by your partner's plan", currentPlanCoverageLine(coveredByPartner, StorePartnerLink.Unknown))
    }

    @Test
    fun aCoveredPartnerWaitingForTheIncludedUnitsSeesAVagueLine() {
        val waiting = storePartnerBenefitCopy(coveredByPartner, linkedToSam, includedAllowancePending = true)
        assertEquals("Your included Pineapple Like starts soon.", waiting.secondary)
        val select = coveredByPartner.copy(tier = SubscriptionTier.SELECT, displayName = "Pynapli Select")
        val selectLine = storePartnerBenefitCopy(select, linkedToSam, includedAllowancePending = true).secondary
        assertEquals("Your included Pineapple Likes and Boost start soon.", selectLine)
        // Founder rule: never when likes arrive, so no digits at all.
        listOf(waiting.secondary, selectLine).forEach { line -> assertTrue(line.orEmpty().none { it.isDigit() }) }

        assertEquals("Your accounts stay separate.", storePartnerBenefitCopy(coveredByPartner, linkedToSam).secondary)
    }

    @Test
    fun aPromoPlanNeverClaimsToCoverThePartnerNorPromisesAChoice() {
        // SUB-0 (UX-1): a promo/admin member has nothing to choose or link here.
        listOf(promoSelect, promoSelect.copy(source = EntitlementSource.ADMIN)).forEach { grant ->
            listOf(linkedToSam, StorePartnerLink.None, StorePartnerLink.Unknown).forEach { link ->
                val copy = storePartnerBenefitCopy(grant, link)
                assertEquals(INCLUDED_PLAN_HEADLINE, copy.headline)
                assertEquals(INCLUDED_PLAN_SUPPORTING, copy.supporting)
                assertNull(copy.secondary)
            }
        }
        assertEquals("Covers your account only", currentPlanCoverageLine(promoSelect, linkedToSam))
        assertEquals("Core discovery and safety included", currentPlanCoverageLine(free, linkedToSam))
    }

    @Test
    fun aPromoPlanExplainsWhereItComesFromWithItsEndDate() {
        assertEquals(listOf("Your plan is included with your account."), currentPlanNotes(promoSelect, ownSubscription = null, subscriptionPurchasePending = false))
        val withEnd = currentPlanNotes(promoSelect.copy(endsAt = "2026-12-12T12:00:00Z"), ownSubscription = null, subscriptionPurchasePending = false)
        assertEquals(1, withEnd.size)
        assertTrue(withEnd.single().startsWith("Your plan is included with your account until Dec "))
        assertEquals(
            listOf("Your plan is included with your account.", INCLUDED_PLAN_OWN_SUBSCRIPTION_LINE),
            currentPlanNotes(promoSelect, OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.ACTIVE), subscriptionPurchasePending = false),
        )
    }

    @Test
    fun anOwnPlanThatIsNotRunningYetPromisesNoChoice() {
        val copy = storePartnerBenefitCopy(free, linkedToSam, ownPlanNotActiveYet = true)

        assertEquals(ONE_SUBSCRIPTION_HEADLINE, copy.headline)
        assertEquals(OWN_PLAN_NOT_ACTIVE_SUPPORTING, copy.supporting)
        assertTrue("Choose" !in copy.supporting)
    }

    @Test
    fun currentPlanNotesNameThePaymentProblemThePartnerPlanAndAPendingCheckout() {
        val held = OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.PAYMENT_ISSUE)
        val paused = OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.PENDING)
        val active = OwnSubscriptionDto(SubscriptionTier.SOCIAL, OwnSubscriptionState.ACTIVE)

        assertEquals(listOf(PAYMENT_ISSUE_LINE), currentPlanNotes(free, held, subscriptionPurchasePending = false))
        assertEquals(listOf(OWN_SUBSCRIPTION_PENDING_LINE), currentPlanNotes(free, paused, subscriptionPurchasePending = true))
        assertEquals(listOf(PARTNER_MANAGES_PLAN_LINE), currentPlanNotes(coveredByPartner, null, subscriptionPurchasePending = false))
        assertEquals(listOf(PARTNER_COVERS_OWN_SUBSCRIPTION_LINE), currentPlanNotes(coveredByPartner, active, subscriptionPurchasePending = false))
        assertEquals(listOf(PURCHASE_CONFIRMING_LINE), currentPlanNotes(free, null, subscriptionPurchasePending = true))
        assertEquals(emptyList(), currentPlanNotes(ownSelect, active.copy(tier = SubscriptionTier.SELECT), subscriptionPurchasePending = false))
        assertEquals(emptyList(), currentPlanNotes(free, null, subscriptionPurchasePending = false))
    }

    @Test
    fun aPaymentProblemSaysThePlanEndsUnlessFixedNotThatItRenews() {
        val endsAt = "2026-12-15T12:00:00Z"
        val date = endsAt.storeDateLabel()
        val ownWithDate = ownSelect.copy(endsAt = endsAt)
        val held = OwnSubscriptionDto(SubscriptionTier.SELECT, OwnSubscriptionState.PAYMENT_ISSUE)
        val active = OwnSubscriptionDto(SubscriptionTier.SELECT, OwnSubscriptionState.ACTIVE)

        assertEquals("Ends $date unless your payment is fixed", currentPlanRenewalLine(ownWithDate, held))
        assertEquals("Renews $date unless cancelled", currentPlanRenewalLine(ownWithDate, active))
        assertEquals("Renews $date unless cancelled", currentPlanRenewalLine(ownWithDate, null))
        // A partner-covered member's own held subscription doesn't change when the partner's plan renews.
        assertEquals(
            "Through your partner's plan · renews $date",
            currentPlanRenewalLine(coveredByPartner.copy(endsAt = endsAt), held),
        )
        assertNull(currentPlanRenewalLine(promoSelect.copy(endsAt = endsAt), null))
        assertNull(currentPlanRenewalLine(ownSelect.copy(endsAt = null), held))
    }

    @Test
    fun theLinkComesFromTheLoadedProfileLinks() {
        val link =
            ProfileLinkUi(
                linkId = "link-1",
                otherUserId = "partner-1",
                otherDisplayName = "Sam",
                otherPhotoUrl = null,
                status = "active",
                direction = "current",
                createdAt = "2026-11-01T00:00:00Z",
                acceptedAt = "2026-11-01T00:00:00Z",
                unlinkedAt = null,
            )

        assertEquals(linkedToSam, ProfileLinksUiState(current = link).toStorePartnerLink())
        assertEquals(StorePartnerLink.Unknown, ProfileLinksUiState(isLoading = true).toStorePartnerLink())
        assertEquals(StorePartnerLink.None, ProfileLinksUiState().toStorePartnerLink())
    }
}
