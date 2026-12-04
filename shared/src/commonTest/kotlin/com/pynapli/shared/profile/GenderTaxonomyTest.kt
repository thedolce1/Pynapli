package com.pynapli.shared.profile

import com.pynapli.shared.network.dto.TonightMemberKinds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** S2-4c (founder decision 2026-12-03): gender is one of five keys and required. */
class GenderTaxonomyTest {
    @Test
    fun genderHasExactlyTheFiveKeysAndOrientationKeepsSelfDescribe() {
        assertEquals(setOf("man", "woman", "trans_man", "trans_woman", "non_binary"), ProfileTaxonomies.genderKeys)
        assertTrue(ProfileTaxonomies.SELF_DESCRIBE in ProfileTaxonomies.orientationKeys)
    }

    @Test
    fun aMemberNeedsAGenderUntilTheyPickOneOfTheFive() {
        assertTrue(ProfileTaxonomies.needsGender(null))
        assertTrue(ProfileTaxonomies.needsGender(""))
        assertTrue(ProfileTaxonomies.needsGender("self_describe"), "a legacy self-described gender counts as unpicked")
        ProfileTaxonomies.genderKeys.forEach { assertFalse(ProfileTaxonomies.needsGender(it), it) }
    }

    @Test
    fun everyGenderHasAKindAndNoGenderHasNone() {
        ProfileTaxonomies.genderKeys.forEach { assertTrue(TonightMemberKinds.singleKindsFor(it).isNotEmpty(), it) }
        assertEquals(emptyList(), TonightMemberKinds.singleKindsFor(null))
        assertEquals(emptyList(), TonightMemberKinds.singleKindsFor("self_describe"))
    }
}
