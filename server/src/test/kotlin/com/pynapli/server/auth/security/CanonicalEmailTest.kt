package com.pynapli.server.auth.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** S2-4c: aliases of one mailbox share a canonical form (and so one gender lock fingerprint). */
class CanonicalEmailTest {
    @Test
    fun plusTagsAreRemovedOnEveryDomain() {
        assertEquals("alex@example.com", canonicalEmail("alex+pynapli@example.com"))
        assertEquals("alex@example.com", canonicalEmail("alex+a+b@example.com"))
        assertEquals("alex@gmail.com", canonicalEmail("alex+second@gmail.com"))
    }

    @Test
    fun gmailIgnoresDotsAndGooglemailIsGmail() {
        assertEquals("alexsmith@gmail.com", canonicalEmail("alex.smith@gmail.com"))
        assertEquals("alexsmith@gmail.com", canonicalEmail("a.l.e.x.s.m.i.t.h+x@googlemail.com"))
        assertEquals("alexsmith@gmail.com", canonicalEmail("alexsmith@googlemail.com"))
        assertEquals(canonicalEmailHash("alex.smith+tag@googlemail.com"), canonicalEmailHash("alexsmith@gmail.com"))
    }

    @Test
    fun dotsOnOtherDomainsAreKept() {
        assertEquals("alex.smith@example.com", canonicalEmail("alex.smith@example.com"))
        assertNotEquals(canonicalEmailHash("alex.smith@example.com"), canonicalEmailHash("alexsmith@example.com"))
        // Only the exact Google consumer domains: a lookalike keeps its dots.
        assertEquals("alex.smith@gmail.co", canonicalEmail("alex.smith@gmail.co"))
    }

    @Test
    fun caseAndWhitespaceAreNormalisedFirst() {
        assertEquals("alexsmith@gmail.com", canonicalEmail("  Alex.Smith+Promo@GMail.COM \n"))
        assertEquals(canonicalEmailHash("ALEX@EXAMPLE.COM "), canonicalEmailHash("alex@example.com"))
    }

    @Test
    fun theHashIsEncodedLikeEmailHashAndAPlainAddressMatchesIt() {
        // Nothing to strip: the canonical hash is the address's own email_hash.
        assertEquals(Sha256.hash(normalizeEmail("Plain@Example.com")), canonicalEmailHash("Plain@Example.com"))
    }

    @Test
    fun anAddressThatWouldCanonicaliseToNothingIsKeptAsIs() {
        assertEquals("+tag@example.com", canonicalEmail("+tag@example.com"))
        assertEquals(".@gmail.com", canonicalEmail(".@gmail.com"))
        assertEquals("no-at-sign", canonicalEmail(" No-At-Sign "))
    }
}
