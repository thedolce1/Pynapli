package com.pynapli.server.profile

import com.pynapli.server.db.inTransaction
import com.pynapli.server.moderation.insertAdminAuditLog
import com.pynapli.shared.profile.ProfileTaxonomies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.Date
import java.util.UUID
import javax.sql.DataSource

internal class JdbcProfileMutationActions(
    private val dataSource: DataSource,
    private val readActions: JdbcProfileReadActions,
) {
    suspend fun updateProfile(
        userId: UUID,
        update: ProfileUpdate,
    ): MeRecord? =
        withContext(Dispatchers.IO) {
            val updated =
                dataSource.connection.use { connection ->
                    connection.inTransaction {
                        // S2-4c gender lock: decided on the row-locked stored gender, in this transaction,
                        // so two concurrent edits cannot both use the one change.
                        val stored = (connection.lockProfileGender(userId) ?: return@inTransaction false).gender
                        val from = stored?.takeIf { it in ProfileTaxonomies.genderKeys }
                        // Absent = the stored gender as read here (a legacy key is dropped); never cleared
                        // once set, even if a request raced past the service's check.
                        val newGender = (if (update.genderProvided) update.gender else null) ?: from
                        val write =
                            decideMemberGenderWrite(
                                storedGender = stored,
                                newGender = newGender,
                                editorChanges = connection.editorGenderChanges(userId),
                                sourceHint = update.genderSourceHint,
                            )
                        // SEC-1 birthdate lock, on the same locked row (BirthdateLock.kt).
                        val birthdateRow = connection.lockedBirthdate(userId)
                        val birthdateChanged =
                            decideMemberBirthdateWrite(
                                stored = birthdateRow.birthdate,
                                requested = update.birthdate,
                                ageVerified = birthdateRow.ageVerified,
                                lastChangedAt = birthdateRow.changedAt,
                                now = birthdateRow.now,
                            )
                        connection
                            .prepareStatement(
                                """
                                UPDATE profiles
                                SET display_name = ?,
                                    birthdate = ?,
                                    birthdate_changed_at = CASE WHEN ? THEN now() ELSE birthdate_changed_at END,
                                    display_age = ?,
                                    gender = ?,
                                    orientation = ?,
                                    orientation_detail = ?,
                                    relationship_context = ?,
                                    discovery_style = COALESCE(?, discovery_style),
                                    bio = CASE WHEN ? THEN ?::text ELSE bio END,
                                    lifestyle_tags = CASE WHEN ? THEN ?::text[] ELSE lifestyle_tags END,
                                    logistics_tags = CASE WHEN ? THEN ?::text[] ELSE logistics_tags END,
                                    intents = CASE WHEN ? THEN ?::text[] ELSE intents END,
                                    neighborhood = CASE WHEN ? THEN ?::text ELSE neighborhood END,
                                    experience_level = CASE WHEN ? THEN ?::text ELSE experience_level END,
                                    boundaries = CASE WHEN ? THEN ?::text[] ELSE boundaries END,
                                    -- S2-4a: never NULL (NOT NULL DEFAULT '{}'); an empty list = anyone.
                                    looking_for = CASE WHEN ? THEN ?::text[] ELSE looking_for END,
                                    profile_completeness_score = ?,
                                    updated_at = now()
                                WHERE user_id = ?
                                """.trimIndent(),
                            ).use { statement ->
                                statement.setString(1, update.displayName)
                                statement.setDate(2, update.birthdate?.let { Date.valueOf(it) })
                                statement.setBoolean(3, birthdateChanged)
                                update.displayAge?.let { statement.setInt(4, it) } ?: statement.setNull(4, java.sql.Types.INTEGER)
                                statement.setString(5, newGender)
                                statement.setString(6, update.orientation)
                                statement.setString(7, update.orientationDetail)
                                statement.setString(8, update.relationshipContext)
                                statement.setString(9, update.discoveryStyle)
                                statement.setBoolean(10, update.bioProvided)
                                statement.setString(11, update.bio)
                                // Provided-but-empty tag lists store NULL: the V36 "opted out"
                                // shape, so cleared profiles drop out of tag-filtered discovery.
                                statement.setBoolean(12, update.lifestyleTags != null)
                                statement.setArray(13, connection.toTextArrayOrNull(update.lifestyleTags))
                                statement.setBoolean(14, update.logisticsTags != null)
                                statement.setArray(15, connection.toTextArrayOrNull(update.logisticsTags))
                                statement.setBoolean(16, update.intents != null)
                                statement.setArray(17, connection.toTextArrayOrNull(update.intents))
                                statement.setBoolean(18, update.neighborhoodProvided)
                                statement.setString(19, update.neighborhood)
                                statement.setBoolean(20, update.experienceLevelProvided)
                                statement.setString(21, update.experienceLevel)
                                statement.setBoolean(22, update.boundaries != null)
                                statement.setArray(23, connection.toTextArrayOrNull(update.boundaries))
                                statement.setBoolean(24, update.lookingFor != null)
                                statement.setArray(25, connection.createArrayOf("text", update.lookingFor.orEmpty().toTypedArray()))
                                statement.setInt(26, update.profileCompletenessScore)
                                statement.setObject(27, userId)
                                statement.executeUpdate()
                            }
                        if (write is GenderWrite.Record) {
                            connection.insertGenderChange(userId, write, changedBy = null)
                            // A real change (never a first set): unanswered likes retired, Psync cancelled, Tonight ended.
                            if (write.fromGender != null) connection.applyGenderChangeConsequences(userId)
                        }
                        true
                    }
                }
            if (!updated) return@withContext null
            readActions.getMe(userId)
        }

    suspend fun updateDiscoverySettings(
        userId: UUID,
        update: DiscoverySettingsUpdate,
    ): MeRecord? =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement(
                        """
                        UPDATE discovery_settings
                        SET grid_visible = COALESCE(?::boolean, grid_visible),
                            swipe_visible = COALESCE(?::boolean, swipe_visible),
                            show_distance = COALESCE(?::boolean, show_distance),
                            show_in_viewed_lists = COALESCE(?::boolean, show_in_viewed_lists),
                            allow_grid_messages = COALESCE(?::boolean, allow_grid_messages),
                            grid_message_policy = COALESCE(?::text, grid_message_policy),
                            allow_flirts = COALESCE(?::boolean, allow_flirts),
                            allow_intro_notes = COALESCE(?::boolean, allow_intro_notes),
                            allow_album_requests = COALESCE(?::boolean, allow_album_requests),
                            visible_while_traveling = COALESCE(?::boolean, visible_while_traveling),
                            share_psync_solo_matches = COALESCE(?::boolean, share_psync_solo_matches),
                            partner_visibility = COALESCE(?::text, partner_visibility),
                            show_met_in_person_badge = COALESCE(?::boolean, show_met_in_person_badge),
                            -- S2-4a "Who can like me": null = unchanged; never NULL in the column.
                            likes_from = COALESCE(?::text[], likes_from),
                            updated_at = now()
                        WHERE user_id = ?
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, update.gridVisible)
                        statement.setObject(2, update.swipeVisible)
                        statement.setObject(3, update.showDistance)
                        statement.setObject(4, update.showInViewedLists)
                        statement.setObject(5, update.allowGridMessages)
                        statement.setString(6, update.gridMessagePolicy)
                        statement.setObject(7, update.allowFlirts)
                        statement.setObject(8, update.allowIntroNotes)
                        statement.setObject(9, update.allowAlbumRequests)
                        statement.setObject(10, update.visibleWhileTraveling)
                        statement.setObject(11, update.sharePsyncSoloMatches)
                        statement.setString(12, update.partnerVisibility)
                        statement.setObject(13, update.showMetInPersonBadge)
                        statement.setArray(14, update.likesFrom?.let { connection.createArrayOf("text", it.toTypedArray()) })
                        statement.setObject(15, userId)
                        if (statement.executeUpdate() == 0) return@withContext null
                    }
            }

            readActions.getMe(userId)
        }

    /**
     * Support's gender change (S2-4c): sets [gender] whatever the member's lock, records a 'support'
     * row with [adminActorId] and, in the SAME transaction, the `user_gender_set` admin audit row with
     * [reason] (from = the row-locked stored value, NULL when it was none or outside the five). A real
     * change also applies [applyGenderChangeConsequences]. The same gender again writes nothing at all
     * (no history, no audit) and answers [AdminGenderSetOutcome.Unchanged]. Null when the member is
     * missing.
     */
    suspend fun adminSetGender(
        userId: UUID,
        gender: String,
        adminActorId: String,
        reason: String,
    ): AdminGenderSetResult? =
        withContext(Dispatchers.IO) {
            val outcome =
                dataSource.connection.use { connection ->
                    connection.inTransaction<AdminGenderSetOutcome?> {
                        val stored = (connection.lockProfileGender(userId) ?: return@inTransaction null).gender
                        if (stored == gender) return@inTransaction AdminGenderSetOutcome.Unchanged
                        connection
                            .prepareStatement("UPDATE profiles SET gender = ?, updated_at = now() WHERE user_id = ?")
                            .use { statement ->
                                statement.setString(1, gender)
                                statement.setObject(2, userId)
                                statement.executeUpdate()
                            }
                        val from = stored?.takeIf { it in ProfileTaxonomies.genderKeys }
                        connection.insertGenderChange(
                            userId,
                            GenderWrite.Record(fromGender = from, toGender = gender, source = GENDER_SOURCE_SUPPORT),
                            changedBy = adminActorId,
                        )
                        if (from != null) connection.applyGenderChangeConsequences(userId)
                        connection.insertAdminAuditLog(
                            actorId = adminActorId,
                            action = ADMIN_AUDIT_USER_GENDER_SET,
                            targetType = "user",
                            targetId = userId,
                            reason = reason,
                            metadataJson =
                                buildJsonObject {
                                    put("from", stored)
                                    put("to", gender)
                                }.toString(),
                        )
                        AdminGenderSetOutcome.Changed
                    }
                } ?: return@withContext null
            val me = readActions.getMe(userId) ?: return@withContext null
            AdminGenderSetResult(outcome = outcome, me = me)
        }

    suspend fun genderChanges(userId: UUID): List<GenderChangeRecord> =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                connection
                    .prepareStatement(
                        """
                        SELECT from_gender, to_gender, source, changed_by, created_at
                        FROM profile_gender_changes
                        WHERE user_id = ?
                        ORDER BY created_at, id
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, userId)
                        statement.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    add(
                                        GenderChangeRecord(
                                            fromGender = rs.getString("from_gender"),
                                            toGender = rs.getString("to_gender"),
                                            source = rs.getString("source"),
                                            changedBy = rs.getString("changed_by"),
                                            createdAt = rs.getTimestamp("created_at").toInstant(),
                                        ),
                                    )
                                }
                            }
                        }
                    }
            }
        }
}

/** The profile row's gender, read under a row lock for the rest of the transaction (S2-4c). */
private data class LockedGender(
    val gender: String?,
)

/** Null when the member has no profile row. */
private fun Connection.lockProfileGender(userId: UUID): LockedGender? =
    prepareStatement("SELECT gender FROM profiles WHERE user_id = ? FOR UPDATE").use { statement ->
        statement.setObject(1, userId)
        statement.executeQuery().use { rs -> if (rs.next()) LockedGender(rs.getString("gender")) else null }
    }

/** The birthdate inputs to [decideMemberBirthdateWrite], with the database's clock. */
private data class LockedBirthdate(
    val birthdate: java.time.LocalDate?,
    val ageVerified: Boolean,
    val changedAt: java.time.Instant?,
    val now: java.time.Instant,
)

/** Read after [lockProfileGender] in the same transaction, so the row is already locked. */
private fun Connection.lockedBirthdate(userId: UUID): LockedBirthdate =
    prepareStatement(
        "SELECT birthdate, age_verified_at IS NOT NULL AS age_verified, birthdate_changed_at, now() AS db_now FROM profiles WHERE user_id = ?",
    ).use { statement ->
        statement.setObject(1, userId)
        statement.executeQuery().use { rs ->
            rs.next()
            LockedBirthdate(
                birthdate = rs.getDate("birthdate")?.toLocalDate(),
                ageVerified = rs.getBoolean("age_verified"),
                changedAt = rs.getTimestamp("birthdate_changed_at")?.toInstant(),
                now = rs.getTimestamp("db_now").toInstant(),
            )
        }
    }

/** The member's lock-using rows so far ('editor' or 'restored': [LOCKING_GENDER_SOURCES]); one means locked. */
private fun Connection.editorGenderChanges(userId: UUID): Int =
    prepareStatement("SELECT count(*) FROM profile_gender_changes WHERE user_id = ? AND source = ANY(?::text[])").use { statement ->
        statement.setObject(1, userId)
        statement.setArray(2, createArrayOf("text", LOCKING_GENDER_SOURCES.toTypedArray()))
        statement.executeQuery().use { rs ->
            rs.next()
            rs.getInt(1)
        }
    }

private fun Connection.insertGenderChange(
    userId: UUID,
    write: GenderWrite.Record,
    changedBy: String?,
) {
    prepareStatement(
        "INSERT INTO profile_gender_changes (user_id, from_gender, to_gender, source, changed_by) VALUES (?, ?, ?, ?, ?)",
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setString(2, write.fromGender)
        statement.setString(3, write.toGender)
        statement.setString(4, write.source)
        statement.setString(5, changedBy)
        statement.executeUpdate()
    }
}

/** The admin audit action for a support gender change (S2-4c). */
internal const val ADMIN_AUDIT_USER_GENDER_SET = "user_gender_set"

enum class AdminGenderSetOutcome {
    Changed,

    /** The member already had this gender: nothing was written (no history row, no audit row). */
    Unchanged,
}

data class AdminGenderSetResult(
    val outcome: AdminGenderSetOutcome,
    val me: MeRecord,
)
