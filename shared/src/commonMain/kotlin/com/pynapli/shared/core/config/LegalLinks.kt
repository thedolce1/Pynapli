package com.pynapli.shared.core.config

/**
 * Canonical public URLs for the legal surfaces (Phase A5, MODERATION/PRIVACY
 * specs). The documents themselves are drafted in `docs/` (TERMS_DRAFT.md,
 * PRIVACY_POLICY_DRAFT.md, COMMUNITY_GUIDELINES.md); finalizing and publishing
 * them at these URLs is a founder/legal ops step — the in-app wiring is final.
 */
object LegalLinks {
    const val TERMS_OF_SERVICE: String = "https://pynapli.com/terms"
    const val PRIVACY_POLICY: String = "https://pynapli.com/privacy"
    const val COMMUNITY_GUIDELINES: String = "https://pynapli.com/guidelines"

    // Travel mode destinations come from GeoNames, licensed CC BY 4.0, which requires attribution
    // where people see the data (docs/THIRD_PARTY_DATA.md).
    const val GEONAMES: String = "https://www.geonames.org"
    const val GEONAMES_ATTRIBUTION: String = "Place data from GeoNames, licensed under CC BY 4.0."

    // Playing Tonight venues include OpenStreetMap data; the venue table is treated as an ODbL
    // derivative database, which requires this attribution where people see it (THIRD_PARTY_DATA.md).
    const val OSM: String = "https://www.openstreetmap.org/copyright"
    const val OSM_ATTRIBUTION: String = "© OpenStreetMap contributors (ODbL)"
}
