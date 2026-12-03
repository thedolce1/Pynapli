package com.pynapli.server.swipe

import com.pynapli.server.discovery.DiscoveryFilters
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.util.UUID

internal fun PreparedStatement.setNullableUuid(
    index: Int,
    value: UUID?,
) {
    if (value == null) {
        setNull(index, Types.OTHER)
    } else {
        setObject(index, value)
    }
}

internal fun PreparedStatement.executeDeckRankRows(): List<DeckRankRow> =
    executeQuery().use { rs ->
        buildList {
            while (rs.next()) {
                add(rs.readDeckRankRow())
            }
        }
    }

internal fun ResultSet.readDeckRankRow(): DeckRankRow =
    DeckRankRow(
        userId = getObject("user_id", UUID::class.java),
        displayName = getString("display_name"),
        displayAge = getInt("display_age").takeUnless { wasNull() },
        bio = getString("bio"),
        tags = readStringArray("profile_tags"),
        verified = getBoolean("verified"),
        visiting = getBoolean("visiting"),
        showDistance = getBoolean("show_distance"),
        distanceMeters = getDouble("distance_meters"),
        isBoosted = getBoolean("is_boosted"),
        softScore = getInt("soft_score"),
        orderBucket = getInt("order_bucket"),
        orderTiebreak = getLong("order_tiebreak"),
        naturalRank = getLong("natural_rank"),
        groupRank = getLong("group_rank"),
        rankTier = getInt("rank_tier"),
        relaxLevel = getInt("relax_level"),
        orderBand = getInt("order_band"),
        pineappleLikedAt = getTimestamp("pineapple_liked_at")?.toInstant(),
        pineappleNote = getString("pineapple_note"),
    )

// linkedOnly and verifiedCouplesOnly test the linked partner against this viewer (blocks, partner
// visibility, hidden list), so their windows are never shared across viewers.
// The partner filters and "No single men" (PartnerFilterSql) run the same per-viewer partner gate
// as linkedOnly, so they never share a window either (plan G2-3).
internal fun DiscoveryFilters.isRankCacheEligible(): Boolean = linkedOnly == null && !verifiedCouplesOnly && !hasPartnerFilters && !excludeSingleMen

internal fun DiscoveryFilters.rankCacheKey(): String =
    buildString {
        append(minimumAge ?: "")
        append(';')
        append(maximumAge ?: "")
        append(';')
        append(relationshipContexts.keyJoin())
        append(';')
        append(linkedOnly ?: "")
        append(';')
        append(verifiedOnly)
        append(';')
        append(facePhotoVerifiedOnly)
        append(';')
        append(ageVerifiedOnly)
        append(';')
        append(discoveryStyles.keyJoin())
        append(';')
        append(lifestyleTags.keyJoin())
        append(';')
        append(boundaryItems.keyJoin())
        append(';')
        append(logisticsTags.keyJoin())
        append(';')
        append(tonightAvailableOnly)
        append(';')
        append(withPhotosOnly)
        append(';')
        append(hasPrivateAlbumOnly)
        append(';')
        append(intents.keyJoin())
        append(';')
        // Identity filters are hard predicates in the deck SQL, so they MUST be part of the
        // cache class — otherwise two viewers with different gender/orientation filters would
        // share one ranked window. (Added with withPhotosOnly; previously omitted.)
        append(genders.keyJoin())
        append(';')
        append(orientations.keyJoin())
        append(';')
        append(verifiedPreferred)
        append(';')
        // Never cached (see isRankCacheEligible); keyed anyway so a future eligibility change cannot
        // let filtered and unfiltered viewers share a window.
        append(verifiedCouplesOnly)
        // Never cached either; keyed for the same reason. Empty when unset.
        append(partnerScopeKey)
    }

internal fun ResultSet.readStringArray(column: String): List<String> {
    val sqlArray = getArray(column) ?: return emptyList()
    return try {
        @Suppress("UNCHECKED_CAST")
        (sqlArray.array as Array<String?>?)?.filterNotNull().orEmpty()
    } finally {
        sqlArray.free()
    }
}

internal fun ResultSet.readUuidArray(column: String): List<UUID> {
    val sqlArray = getArray(column) ?: return emptyList()
    return try {
        @Suppress("UNCHECKED_CAST")
        (sqlArray.array as Array<UUID?>?)?.filterNotNull().orEmpty()
    } finally {
        sqlArray.free()
    }
}

/**
 * A filter set as key text: sorted, `|`-joined, each value percent-escaped so no value can contain a
 * separator of this key or of the Swipe pool key (`| ; , { } @ =`): two different filter sets never
 * share a cache key (S2-5 review).
 */
internal fun Collection<String>.keyJoin(): String =
    sorted().joinToString("|") { value ->
        buildString {
            value.forEach { c ->
                if (c in KEY_ESCAPED_CHARS) {
                    append('%').append(
                        c.code
                            .toString(16)
                            .uppercase()
                            .padStart(2, '0'),
                    )
                } else {
                    append(c)
                }
            }
        }
    }

private const val KEY_ESCAPED_CHARS = "%|;,{}@="
