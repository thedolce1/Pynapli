package com.pynapli.server.account

import com.pynapli.server.auth.CLEAR_REFRESH_REPLAY_SQL
import com.pynapli.server.auth.social.SealedAppleToken
import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.withConnection
import com.pynapli.server.metinperson.MetInPersonAccountData
import com.pynapli.server.profile.GenderLockFingerprints
import com.pynapli.server.psync.cancelLivePsyncSessionsOf
import com.pynapli.server.psync.erasePsyncDataOf
import com.pynapli.server.retention.TravelRetentionSql
import com.pynapli.server.safetycheckin.deleteSafetyCheckInDataOf
import com.pynapli.server.tonight.checkin.deleteTonightCheckInsOf
import com.pynapli.server.tonight.venues.TonightVenueReportTokens
import com.pynapli.server.tonight.venues.eraseTonightVenueDataOf
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

internal class JdbcAccountDeletionActions(
    private val dataSource: DataSource,
    private val contactBlockTokens: ContactBlockTokens,
    // K3-dependent: required, so a dropped wiring fails the build instead of erasing nothing.
    private val metInPersonAccountData: MetInPersonAccountData,
    // K3 too: recomputes the member's closure report tokens so their reports are erased. Null (tools,
    // older tests) leaves them to the 90-day sweep.
    private val tonightVenueReportTokens: TonightVenueReportTokens? = null,
) {
    // Same K2 key as the contact block tokens, with its own "gender-lock:" prefix (V154).
    private val genderLockFingerprints = GenderLockFingerprints(contactBlockTokens)

    suspend fun deleteAccount(userId: UUID): AccountDeletionResult? {
        // S2-4c gender lock: keep for up to 12 months a keyed one-way code of each sign-in identifier with
        // the gender (only when it has one, so a repeat call on a deleted account writes nothing), so
        // re-registering can't reset the lock. In its OWN transaction committed before the deletion: rows
        // written in the deletion transaction would share its transaction id (xmin) with the anonymised
        // users row, linking the "anonymous" code back to the account. No user id is stored with it. If the
        // deletion then fails, the code exists for a live account, which is harmless (it only presets the
        // gender of a NEW account whose identifier matches, and a live account's identifiers can't sign up).
        dataSource.withConnection { connection ->
            connection.inTransaction { genderLockFingerprints.storeForDeletedAccount(connection, userId) }
        }
        return dataSource.withConnection { connection ->
            connection.inTransaction {
                val deleted = markUserDeleted(connection, userId)
                if (!deleted) {
                    connection.rollback()
                    return@withConnection null
                }
                // P-1: Psync sessions are cancelled FIRST, before anything below takes a key-strength lock on
                // the users row (anonymizeUserIdentity nulls the UNIQUE email_hash, phone_hash and
                // firebase_uid, which takes FOR UPDATE; markUserDeleted above changes no key column, so it
                // holds only FOR NO KEY UPDATE). A Psync completion holds its session row while its
                // swipe_actions / matches inserts take FOR KEY SHARE on this user: cancelling after the
                // anonymisation would wait on that session row while the completion waits on this user row,
                // a deadlock. Session rows first, users key lock second, the order the completion takes.
                connection.cancelLivePsyncSessionsOf(userId)
                // P-5 M11: their name, photos and bio leave every Psync deck history, and their own Psync
                // decisions are deleted (no FK cascade fires on a soft delete).
                connection.erasePsyncDataOf(userId)

                hideProfile(connection, userId)
                removeFromDiscovery(connection, userId)
                clearActiveTravelLocation(connection, userId)
                // GDPR/CCPA erasure: scrub PII while preserving safety/legal audit rows.
                anonymizeUserIdentity(connection, userId)
                // Read in the same transaction that scrubs them: revoked with Apple after the commit.
                val appleTokens = appleTokensOf(connection, userId)
                anonymizeAuthIdentities(connection, userId)
                anonymizeProfile(connection, userId)
                val purgedLocationCount = purgeExactLocation(connection, userId)
                purgeFavoritesAndLastActive(connection, userId)
                releaseContactBlocks(connection, userId)
                // Met in person: confirmations given (by token) and received, and the badge.
                metInPersonAccountData.erase(connection, userId)
                val endedPartnerLinkCount = endActivePartnerLinks(connection, userId)
                // After the links end: ending them fires the history trigger, which would record again.
                purgeLinkHistory(connection, userId)
                val softDeletedMediaCount = softDeleteOwnedMedia(connection, userId)
                // RT-5 D1: a couple selfie holds the partner's face too, whoever took it.
                closeCoupleVerificationsOf(connection, userId)
                val revokedSessionCount = revokeSessions(connection, userId)
                disablePushDevices(connection, userId)
                // Nothing they started keeps running for other people: live Tonight sessions end
                // (Psync sessions were cancelled first, above: their likes are never delivered), and
                // pushes still queued to or about them are dropped.
                endLiveSessions(connection, userId)
                dropPendingNotifications(connection, userId)
                // SEC-7 (#12/#13): the rest of what the account did goes now, not with the 90-day sweeps.
                eraseAccountActivityData(connection, userId)
                // SEC-3 finding 53: no export link outlives the account; the archives are deleted after
                // the commit (AccountExportArchivePurger), retried by the export worker until done.
                expireDataExports(connection, userId)
                recordDeletionEvent(connection, userId, revokedSessionCount)

                connection.commit()
                AccountDeletionResult(
                    userId = userId,
                    revokedSessionCount = revokedSessionCount,
                    purgedLocationCount = purgedLocationCount,
                    endedPartnerLinkCount = endedPartnerLinkCount,
                    softDeletedMediaCount = softDeletedMediaCount,
                    appleTokens = appleTokens,
                )
            }
        }
    }

    private fun appleTokensOf(
        connection: Connection,
        userId: UUID,
    ): List<SealedAppleToken> =
        connection
            .prepareStatement(
                """
                SELECT id, apple_client_id, apple_refresh_token_sealed
                FROM auth_identities
                WHERE user_id = ? AND provider = 'apple'
                  AND apple_refresh_token_sealed IS NOT NULL AND apple_client_id IS NOT NULL
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                SealedAppleToken(
                                    identityId = rs.getObject("id", UUID::class.java),
                                    clientId = rs.getString("apple_client_id"),
                                    sealed = rs.getBytes("apple_refresh_token_sealed"),
                                ),
                            )
                        }
                    }
                }
            }

    private fun endLiveSessions(
        connection: Connection,
        userId: UUID,
    ) {
        // Tonight T4b: any venue check-in goes first (no history is ever kept).
        connection.deleteTonightCheckInsOf(userId)
        // Swipe S2-1: unmatch records in both directions (accounts are soft-deleted, so the FK cascade
        // never fires; ids are never reused, so nothing needs them once the account is gone).
        connection
            .prepareStatement("DELETE FROM swipe_unmatches WHERE user_a = ? OR user_b = ?")
            .use { statement ->
                statement.setObject(1, userId)
                statement.setObject(2, userId)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                UPDATE tonight_sessions
                SET status = 'ended', ended_at = COALESCE(ended_at, now())
                WHERE status IN ('proposed', 'scheduled', 'active')
                  AND id IN (SELECT session_id FROM tonight_session_participants WHERE user_id = ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
        // Psync sessions were already cancelled at the start of the transaction (deleteAccount, P-1).
        connection.deleteSafetyCheckInDataOf(userId)
        // Tonight venue suggestions still pending under their name (T4a).
        connection.eraseTonightVenueDataOf(userId, tonightVenueReportTokens)
    }

    private fun dropPendingNotifications(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE notification_outbox
                SET status = 'skipped', last_error = 'ACCOUNT_DELETED', updated_at = now()
                WHERE status = 'pending'
                  AND (recipient_user_id = ? OR actor_user_id = ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setObject(2, userId)
                statement.executeUpdate()
            }
    }

    /**
     * SEC-7 (#12/#13): the member's own swipes, their activity (sent and received), every notification to or
     * about them, their saved filters, and their Travel trips and points. A Travel point someone else's like
     * still references (a Psync session's) loses its place instead of its row ([TravelRetentionSql]).
     */
    private fun eraseAccountActivityData(
        connection: Connection,
        userId: UUID,
    ) {
        val byUser =
            listOf(
                // Their own swipes first: then only another member's like can still reference their Travel points.
                "DELETE FROM swipe_actions WHERE actor_user_id = ?" to 1,
                "DELETE FROM activity_events WHERE actor_user_id = ? OR recipient_user_id = ? OR target_user_id = ?" to 3,
                "DELETE FROM notification_outbox WHERE recipient_user_id = ? OR actor_user_id = ?" to 2,
                "DELETE FROM saved_grid_filters WHERE user_id = ?" to 1,
                "DELETE FROM saved_swipe_filters WHERE user_id = ?" to 1,
                "DELETE FROM travel_trips WHERE user_id = ?" to 1,
                // SEC-7 review: a Psync session's city goes with the Travel point it came from.
                TravelRetentionSql.clearPsyncLocationLabels("tl.user_id = ?") to 1,
                TravelRetentionSql.scrubReferencedPoints("tl.user_id = ?") to 1,
                TravelRetentionSql.deleteUnreferencedPoints("tl.user_id = ?") to 1,
            )
        byUser.forEach { (sql, binds) ->
            connection.prepareStatement(sql).use { statement ->
                for (index in 1..binds) statement.setObject(index, userId)
                statement.executeUpdate()
            }
        }
    }

    private fun markUserDeleted(
        connection: Connection,
        userId: UUID,
    ): Boolean {
        connection
            .prepareStatement(
                """
                UPDATE users
                SET status = 'deleted',
                    deleted_at = COALESCE(deleted_at, now()),
                    updated_at = now()
                WHERE id = ?
                  AND deleted_at IS NULL
                  AND status <> 'deleted'
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                return statement.executeUpdate() > 0
            }
    }

    private fun hideProfile(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE profiles
                SET visibility_status = 'hidden',
                    updated_at = now()
                WHERE user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }

    private fun removeFromDiscovery(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE discovery_settings
                SET grid_visible = false,
                    swipe_visible = false,
                    events_visible = false,
                    show_in_viewed_lists = false,
                    allow_grid_messages = false,
                    allow_flirts = false,
                    allow_intro_notes = false,
                    allow_album_requests = false,
                    visible_while_traveling = false,
                    updated_at = now()
                WHERE user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }

    private fun clearActiveTravelLocation(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE travel_locations
                SET status = 'cleared',
                    active_until = now()
                WHERE user_id = ?
                  AND status = 'active'
                  AND active_until IS NULL
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }

    private fun anonymizeUserIdentity(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE users
                SET email_hash = NULL,
                    -- S2-4c (V155): the canonical address hash goes with the address hash.
                    email_canonical_hash = NULL,
                    phone_hash = NULL,
                    firebase_uid = NULL,
                    updated_at = now()
                WHERE id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }

    private fun anonymizeAuthIdentities(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE auth_identities
                SET provider_subject = 'deleted:' || id,
                    password_hash = NULL,
                    password_salt = NULL,
                    password_iterations = NULL,
                    provider_email_hint = NULL,
                    email_verified = false,
                    apple_refresh_token_sealed = NULL,
                    apple_client_id = NULL
                WHERE user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }

    private fun anonymizeProfile(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE profiles
                SET display_name = NULL,
                    bio = NULL,
                    neighborhood = NULL,
                    birthdate = NULL,
                    gender = NULL,
                    gender_detail = NULL,
                    orientation = NULL,
                    orientation_detail = NULL,
                    lifestyle_tags = NULL,
                    experience_level = NULL,
                    boundaries = NULL,
                    logistics_tags = NULL,
                    intents = NULL,
                    -- S2-4a "Looking for" (NOT NULL): back to anyone.
                    looking_for = '{}',
                    updated_at = now()
                WHERE user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }

    private fun purgeExactLocation(
        connection: Connection,
        userId: UUID,
    ): Int {
        connection
            .prepareStatement(
                """
                DELETE FROM user_locations
                WHERE user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                return statement.executeUpdate()
            }
    }

    /** Their private Favorites (both directions) and last-active timestamp go with the account. */
    private fun purgeFavoritesAndLastActive(
        connection: Connection,
        userId: UUID,
    ) {
        connection.prepareStatement("DELETE FROM favorite_profiles WHERE user_id = ? OR favorite_user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.setObject(2, userId)
            statement.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM user_last_active WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }

    /**
     * "Hide from people you know" (TRUST_AND_SAFETY_SPEC, "Contact blocks"): the addresses this person
     * added go with the account; rows other people added that point at this person (hidden or exempt)
     * go back to pending, so they bind again only if the address re-registers and is verified, and
     * tombstones pointing at this person are deleted (there is nobody left to hide anything from); and
     * the account's own contact token is cleared (users is anonymised, not deleted, so each is explicit).
     * The blocker's own rows, tombstones included, are deleted.
     */
    private fun releaseContactBlocks(
        connection: Connection,
        userId: UUID,
    ) {
        connection.prepareStatement("DELETE FROM contact_blocks WHERE blocker_user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
        connection
            .prepareStatement("DELETE FROM contact_blocks WHERE target_token IN (?, ?) AND released_at IS NOT NULL")
            .use { statement ->
                statement.setString(1, contactBlockTokens.targetToken(userId))
                statement.setString(2, contactBlockTokens.exemptToken(userId))
                statement.executeUpdate()
            }
        connection
            .prepareStatement("UPDATE contact_blocks SET target_token = NULL WHERE target_token IN (?, ?)")
            .use { statement ->
                statement.setString(1, contactBlockTokens.targetToken(userId))
                statement.setString(2, contactBlockTokens.exemptToken(userId))
                statement.executeUpdate()
            }
        connection.prepareStatement("UPDATE users SET contact_token = NULL WHERE id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }

    /** The durable partner-link record (V124) and the gender change history (V151) go with the person. */
    private fun purgeLinkHistory(
        connection: Connection,
        userId: UUID,
    ) {
        connection.prepareStatement("DELETE FROM profile_link_history WHERE user_id = ? OR linked_user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.setObject(2, userId)
            statement.executeUpdate()
        }
        // RT-3 (C4): the unlink log (V169). Runs after endActivePartnerLinks, whose unlink the trigger has
        // just logged. This account's own rows go; on the other person's rows only this account's id is
        // cleared, so their unlink still counts toward their cooldown (a throwaway that deletes itself
        // must not reset its partner's escalation).
        connection.prepareStatement("DELETE FROM profile_link_unlinks WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
        connection.prepareStatement("UPDATE profile_link_unlinks SET linked_user_id = NULL WHERE linked_user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
        // S2-4c: the gender change history (V151) goes with the person too (users is anonymised, not
        // deleted, so the ON DELETE CASCADE alone would never fire).
        connection.prepareStatement("DELETE FROM profile_gender_changes WHERE user_id = ?").use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }

    /**
     * Ends the account's active link (both rows `unlinked`) and its pending invites, both directions.
     * RT-3 (red team R4): a pending invite is `declined`, never `unlinked`, so a throwaway that invites
     * someone and deletes itself can't put them in a link cooldown (only links that were actually active
     * count). The deleted account can't invite again, so the decline's 7-day re-invite rule binds no one.
     */
    private fun endActivePartnerLinks(
        connection: Connection,
        userId: UUID,
    ): Int {
        val declined =
            connection
                .prepareStatement(
                    """
                    UPDATE user_profile_links
                    SET status = 'declined',
                        updated_at = now()
                    WHERE (user_id = ? OR linked_user_id = ?)
                      AND status = 'pending'
                      AND unlinked_at IS NULL
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, userId)
                    statement.executeUpdate()
                }
        val unlinked =
            connection
                .prepareStatement(
                    """
                    UPDATE user_profile_links
                    SET status = 'unlinked',
                        unlinked_at = COALESCE(unlinked_at, now()),
                        updated_at = now()
                    WHERE (user_id = ? OR linked_user_id = ?)
                      AND status = 'active'
                      AND unlinked_at IS NULL
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.setObject(2, userId)
                    statement.executeUpdate()
                }
        return declined + unlinked
    }

    private fun softDeleteOwnedMedia(
        connection: Connection,
        userId: UUID,
    ): Int {
        connection
            .prepareStatement(
                """
                UPDATE media_assets
                SET deleted_at = COALESCE(deleted_at, now()),
                    updated_at = now()
                WHERE owner_user_id = ?
                  AND deleted_at IS NULL
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                return statement.executeUpdate()
            }
    }

    /**
     * RT-5 D1: closes the open couple verification attempts [userId] took or appears in (as the
     * partner), and soft-deletes the selfie of every couple attempt they appear in, so the next
     * PhotoVerificationRetentionWorker sweep deletes it (the selfie belongs to whoever took it, so
     * [softDeleteOwnedMedia] alone would keep the partner's face until the usual retention).
     */
    private fun closeCoupleVerificationsOf(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE photo_verifications
                SET status = 'expired',
                    decided_at = COALESCE(decided_at, now()),
                    updated_at = now()
                WHERE kind = 'couple'
                  AND (user_id = ? OR partner_user_id = ?)
                  AND status IN ('challenged', 'pending')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setObject(2, userId)
                statement.executeUpdate()
            }
        connection
            .prepareStatement(
                """
                UPDATE media_assets
                SET deleted_at = COALESCE(deleted_at, now()),
                    updated_at = now()
                WHERE intended_album_kind = 'verification'
                  AND deleted_at IS NULL
                  AND id IN (
                      SELECT media_asset_id
                      FROM photo_verifications
                      WHERE kind = 'couple'
                        AND (user_id = ? OR partner_user_id = ?)
                        AND media_asset_id IS NOT NULL
                  )
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setObject(2, userId)
                statement.executeUpdate()
            }
    }

    // Includes devices registered before push devices followed sessions (session_id NULL).
    private fun disablePushDevices(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE push_devices
                SET disabled_at = now(),
                    notifications_enabled = false,
                    updated_at = now()
                WHERE user_id = ?
                  AND disabled_at IS NULL
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }

    private fun revokeSessions(
        connection: Connection,
        userId: UUID,
    ): Int {
        connection
            .prepareStatement(
                """
                UPDATE user_sessions
                SET revoked_at = now(),
                    $CLEAR_REFRESH_REPLAY_SQL
                WHERE user_id = ?
                  AND revoked_at IS NULL
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                return statement.executeUpdate()
            }
    }

    private fun expireDataExports(
        connection: Connection,
        userId: UUID,
    ) {
        connection
            .prepareStatement(
                """
                UPDATE account_data_export_requests
                SET status = 'expired', download_url = NULL, error_message = NULL
                WHERE user_id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeUpdate()
            }
    }

    private fun recordDeletionEvent(
        connection: Connection,
        userId: UUID,
        revokedSessionCount: Int,
    ) {
        connection
            .prepareStatement(
                """
                INSERT INTO account_deletion_events (
                    id,
                    user_id,
                    revoked_session_count,
                    retention_note
                )
                VALUES (?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, UUID.randomUUID())
                statement.setObject(2, userId)
                statement.setInt(3, revokedSessionCount)
                statement.setString(4, ACCOUNT_DELETION_RETENTION_NOTE)
                statement.executeUpdate()
            }
    }

    private companion object {
        private const val ACCOUNT_DELETION_RETENTION_NOTE =
            "Account removed from discovery and sessions revoked; safety and legal retention records preserved."
    }
}
