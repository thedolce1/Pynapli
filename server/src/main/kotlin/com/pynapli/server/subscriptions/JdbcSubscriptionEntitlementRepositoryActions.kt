package com.pynapli.server.subscriptions

import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.withConnection
import com.pynapli.server.moderation.insertAdminAuditLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal class JdbcSubscriptionEntitlementActions(
    private val dataSource: DataSource,
) {
    suspend fun findBestActiveEntitlement(
        userId: UUID,
        now: Instant,
    ): ActiveEntitlementRecord? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.loadBestActiveEntitlement(userId, now) }
        }

    suspend fun findActivePartnerLinkActivatedAt(userId: UUID): Instant? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement(
                        """
                        SELECT COALESCE(upl.accepted_at, upl.created_at)
                        FROM user_profile_links upl
                        WHERE upl.user_id = ?
                          AND upl.status = 'active'
                          AND upl.unlinked_at IS NULL
                        ORDER BY COALESCE(upl.accepted_at, upl.created_at) DESC
                        LIMIT 1
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, userId)
                        statement.executeQuery().use { rs ->
                            if (rs.next()) rs.getTimestamp(1)?.toInstant() else null
                        }
                    }
            }
        }

    suspend fun findBestActiveOwnSubscription(
        userId: UUID,
        now: Instant,
    ): SubscriptionRecord? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.loadBestActiveOwnSubscription(userId, now) }
        }

    suspend fun findOwnUnendedStoreSubscription(
        userId: UUID,
        now: Instant,
    ): OwnStoreSubscriptionRecord? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.loadOwnUnendedStoreSubscription(userId, now) }
        }

    suspend fun findBestActiveLinkedPartnerSubscription(
        userId: UUID,
        now: Instant,
    ): LinkedPartnerSubscriptionRecord? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.loadBestActiveLinkedPartnerSubscription(userId, now) }
        }

    suspend fun findBestActiveStoredEntitlement(
        userId: UUID,
        now: Instant,
    ): StoredEntitlementRecord? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.loadBestActiveStoredEntitlement(userId, now) }
        }

    suspend fun listStoredEntitlementsForUser(
        userId: UUID,
        limit: Int,
    ): List<StoredEntitlementRecord> =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> connection.listStoredEntitlementRecordsForUser(userId, limit) }
        }

    suspend fun recordEntitlementListAudit(
        actorId: String,
        userId: UUID,
        reason: String,
    ) {
        dataSource.withConnection { connection ->
            connection.insertAdminAuditLog(
                actorId = actorId,
                action = "subscription_entitlement_list_view",
                targetType = "user",
                targetId = userId,
                reason = reason,
                metadataJson = "{}",
            )
        }
    }

    suspend fun recordPlayStoreSyncAudit(
        actorId: String,
        reason: String,
        limit: Int,
    ) {
        dataSource.withConnection { connection ->
            connection.insertAdminAuditLog(
                actorId = actorId,
                action = "subscription_play_store_sync",
                targetType = "play_store_subscriptions",
                targetId = null,
                reason = reason,
                metadataJson = """{"limit":$limit}""",
            )
        }
    }

    suspend fun grantStoredEntitlement(
        userId: UUID,
        tier: String,
        source: String,
        startsAt: Instant,
        endsAt: Instant?,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val record =
                    grantStoredEntitlementRecord(
                        userId = userId,
                        tier = tier,
                        source = source,
                        startsAt = startsAt,
                        endsAt = endsAt,
                    ) ?: return@inTransaction null
                insertAdminAuditLog(
                    actorId = actorId,
                    action = "subscription_entitlement.grant",
                    targetType = "entitlement",
                    targetId = record.entitlementId,
                    reason = reason,
                    metadataJson =
                        buildJsonObject {
                            put("userId", userId.toString())
                            put("tier", tier)
                            put("source", source)
                            put("startsAt", startsAt.toString())
                            put("endsAt", endsAt?.toString())
                        }.toString(),
                )
                record
            }
        }

    suspend fun revokeStoredEntitlement(
        entitlementId: UUID,
        actorId: String,
        reason: String,
    ): StoredEntitlementRecord? =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                val record = revokeStoredEntitlementRecord(entitlementId) ?: return@inTransaction null
                insertAdminAuditLog(
                    actorId = actorId,
                    action = "subscription_entitlement.revoke",
                    targetType = "entitlement",
                    targetId = record.entitlementId,
                    reason = reason,
                    metadataJson =
                        buildJsonObject {
                            put("userId", record.userId.toString())
                            put("tier", record.tier)
                            put("source", record.source)
                        }.toString(),
                )
                record
            }
        }
}
