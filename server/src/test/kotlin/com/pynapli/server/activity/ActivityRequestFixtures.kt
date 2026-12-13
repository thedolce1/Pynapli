package com.pynapli.server.activity

import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * AC-6 (plan AC-9): the backing state each Requests row is served by (ActivityRequestStateSql). A raw Requests row
 * with nothing behind it is no longer served, so a test that wants one listed seeds what it asks about here.
 */
internal object ActivityRequestFixtures {
    fun DataSource.fixtureUpdate(
        sql: String,
        vararg args: Any?,
    ): Int =
        connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
                statement.executeUpdate()
            }
        }

    fun DataSource.fixtureScalar(
        sql: String,
        vararg args: Any?,
    ): String? =
        connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    /** A raw activity row, as an older server (or a test) wrote it; [metadata] is JSON or null. */
    fun DataSource.insertRequestEvent(
        recipientUserId: UUID,
        actorUserId: UUID,
        eventType: String,
        occurredAt: Instant = Instant.now(),
        metadata: String? = null,
        eventId: UUID = UUID.randomUUID(),
    ): UUID {
        val at = Timestamp.from(occurredAt)
        fixtureUpdate(
            """
            INSERT INTO activity_events (
                id, recipient_user_id, actor_user_id, event_type, target_user_id, aggregate_count,
                first_occurred_at, last_counted_at, occurred_at, updated_at, metadata
            )
            VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?, COALESCE(?::jsonb, '{}'::jsonb))
            """.trimIndent(),
            eventId,
            recipientUserId,
            actorUserId,
            eventType,
            actorUserId,
            at,
            at,
            at,
            at,
            metadata,
        )
        return eventId
    }

    /** Both directions of an active partner link, as the link flow writes it. */
    fun DataSource.linkPartners(
        userA: UUID,
        userB: UUID,
    ) {
        listOf(userA to userB, userB to userA).forEach { (user, linked) ->
            fixtureUpdate(
                """
                INSERT INTO user_profile_links (id, user_id, linked_user_id, status, accepted_at)
                VALUES (?, ?, ?, 'active', now())
                """.trimIndent(),
                UUID.randomUUID(),
                user,
                linked,
            )
        }
    }

    /** A thread [inviter] started, with an open invite for their partner [invitee] (no seat rows: not read here). */
    fun DataSource.seedOpenPartnerChatInvite(
        inviter: UUID,
        invitee: UUID,
        conversationId: UUID = UUID.randomUUID(),
    ): UUID {
        fixtureUpdate(
            """
            INSERT INTO conversations (id, kind, origin, created_by_user_id)
            VALUES (?, 'direct', 'grid', ?)
            ON CONFLICT (id) DO NOTHING
            """.trimIndent(),
            conversationId,
            inviter,
        )
        fixtureUpdate(
            """
            INSERT INTO partner_chat_invites (
                id, thread_id, inviter_user_id, invited_partner_user_id, third_party_status, partner_status
            )
            VALUES (?, ?, ?, ?, 'pending', 'pending')
            """.trimIndent(),
            UUID.randomUUID(),
            conversationId,
            inviter,
            invitee,
        )
        return conversationId
    }

    /** The invited partner answered ([partnerStatus] accepted or declined): the invite is resolved. */
    fun DataSource.resolvePartnerChatInvite(
        conversationId: UUID,
        invitee: UUID,
        partnerStatus: String,
    ) {
        fixtureUpdate(
            """
            UPDATE partner_chat_invites
            SET partner_status = ?, resolved_at = now()
            WHERE thread_id = ? AND invited_partner_user_id = ? AND resolved_at IS NULL
            """.trimIndent(),
            partnerStatus,
            conversationId,
            invitee,
        )
    }

    fun partnerChatInviteMetadata(conversationId: UUID): String = """{"conversationId":"$conversationId"}"""

    fun sessionMetadata(sessionId: UUID): String = """{"sessionId":"$sessionId"}"""

    /** An open Psync invite on the pair's active link: the initiator accepted, [invitee] not yet. */
    fun DataSource.seedPsyncInvite(
        initiator: UUID,
        invitee: UUID,
        sessionId: UUID = UUID.randomUUID(),
        expiresAt: Instant = Instant.now().plus(Duration.ofHours(1)),
    ): UUID {
        val linkId =
            fixtureScalar(
                "SELECT id FROM user_profile_links WHERE user_id = ? AND linked_user_id = ? AND status = 'active'",
                initiator,
                invitee,
            ) ?: error("the pair must be linked first")
        fixtureUpdate(
            """
            INSERT INTO psync_sessions (id, partner_link_id, initiator_user_id, status, deck_size, expires_at)
            VALUES (?, ?::uuid, ?, 'invited', 10, ?)
            """.trimIndent(),
            sessionId,
            linkId,
            initiator,
            Timestamp.from(expiresAt),
        )
        fixtureUpdate(
            """
            INSERT INTO psync_session_participants (session_id, user_id, role, consent_status, approved)
            VALUES (?, ?, 'initiator', 'accepted', true), (?, ?, 'partner', 'pending', false)
            """.trimIndent(),
            sessionId,
            initiator,
            sessionId,
            invitee,
        )
        return sessionId
    }

    /** A together Playing Tonight proposal by [owner], waiting for [partner]. */
    fun DataSource.seedTonightProposal(
        owner: UUID,
        partner: UUID,
        sessionId: UUID = UUID.randomUUID(),
        expiresAt: Instant = Instant.now().plus(Duration.ofHours(3)),
    ): UUID {
        fixtureUpdate(
            """
            INSERT INTO tonight_sessions (id, created_by_user_id, mode, intent, host_mode, status, expires_at)
            VALUES (?, ?, 'together', 'together', 'public_meet_first', 'proposed', ?)
            """.trimIndent(),
            sessionId,
            owner,
            Timestamp.from(expiresAt),
        )
        fixtureUpdate(
            """
            INSERT INTO tonight_session_participants (session_id, user_id, role, approval_status, approved_at)
            VALUES (?, ?, 'owner', 'approved', now()), (?, ?, 'partner', 'pending', NULL)
            """.trimIndent(),
            sessionId,
            owner,
            sessionId,
            partner,
        )
        return sessionId
    }

    private fun privateAlbumId(owner: UUID): UUID = UUID.nameUUIDFromBytes("ac6-private-album:$owner".toByteArray())

    private fun DataSource.ensurePrivateAlbum(owner: UUID): UUID {
        val albumId = privateAlbumId(owner)
        fixtureUpdate(
            """
            INSERT INTO media_albums (id, owner_user_id, kind, title, visibility_status)
            VALUES (?, ?, 'private', 'Private album', 'visible')
            ON CONFLICT (id) DO NOTHING
            """.trimIndent(),
            albumId,
            owner,
        )
        return albumId
    }

    /** [owner] shares their private album with [grantee] (again, after a revoke). */
    fun DataSource.seedAlbumGrant(
        owner: UUID,
        grantee: UUID,
    ) {
        val albumId = ensurePrivateAlbum(owner)
        fixtureUpdate(
            """
            INSERT INTO media_album_access_grants (album_id, owner_user_id, grantee_user_id, granted_by_user_id)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (album_id, grantee_user_id) DO UPDATE
            SET revoked_at = NULL, revoked_by_user_id = NULL, granted_at = now()
            """.trimIndent(),
            albumId,
            owner,
            grantee,
            owner,
        )
    }

    fun DataSource.revokeAlbumGrant(
        owner: UUID,
        grantee: UUID,
    ) {
        fixtureUpdate(
            """
            UPDATE media_album_access_grants SET revoked_at = now(), revoked_by_user_id = owner_user_id
            WHERE album_id = ? AND grantee_user_id = ?
            """.trimIndent(),
            privateAlbumId(owner),
            grantee,
        )
    }

    fun DataSource.deletePrivateAlbum(owner: UUID) {
        fixtureUpdate("UPDATE media_albums SET deleted_at = now() WHERE id = ?", privateAlbumId(owner))
    }

    /** A request from [requester] for [owner]'s private album, at [status] (pending, approved, denied, canceled). */
    fun DataSource.seedAlbumRequest(
        owner: UUID,
        requester: UUID,
        status: String,
    ) {
        val albumId = ensurePrivateAlbum(owner)
        fixtureUpdate(
            """
            INSERT INTO media_album_access_requests (
                id, album_id, owner_user_id, requester_user_id, status, requested_at, decided_at, decided_by_user_id
            )
            VALUES (
                ?, ?, ?, ?, ?, now(),
                CASE WHEN ? = 'pending' THEN NULL ELSE now() END,
                CASE WHEN ? = 'pending' THEN NULL ELSE ?::uuid END
            )
            """.trimIndent(),
            UUID.randomUUID(),
            albumId,
            owner,
            requester,
            status,
            status,
            status,
            owner,
        )
    }
}
