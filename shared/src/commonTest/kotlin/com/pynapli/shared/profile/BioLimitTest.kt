package com.pynapli.shared.profile

import kotlin.test.Test
import kotlin.test.assertEquals

/** Profile slice 3 (founder-approved): a bio is up to 255 characters; the client and server both read this. */
class BioLimitTest {
    @Test
    fun aBioIsUpTo255Characters() {
        assertEquals(255, ProfileTaxonomies.BIO_MAX_LENGTH)
    }
}
