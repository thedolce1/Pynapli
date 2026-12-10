package com.pynapli.server.auth

import com.pynapli.server.auth.security.PasswordHash
import com.pynapli.server.db.inTransaction
import com.pynapli.server.db.withConnection
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

class JdbcPasswordRecoveryRepository(
    private val dataSource: DataSource,
) : PasswordRecoveryRepository {
    private val users = JdbcAuthUserActions(dataSource)

    override suspend fun findEmailIdentity(emailHash: String): EmailIdentityRecord? = users.findEmailIdentity(emailHash)

    override suspend fun findPasswordHash(userId: UUID): PasswordHash? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    SELECT ai.password_hash, ai.password_salt, ai.password_iterations
                    FROM auth_identities ai
                    JOIN users u ON u.id = ai.user_id
                    WHERE ai.user_id = ?
                      AND ai.provider = 'email'
                      AND ai.password_hash IS NOT NULL
                      AND u.deleted_at IS NULL
                    """.trimIndent(),
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs ->
                        if (rs.next()) {
                            PasswordHash(
                                hash = rs.getString("password_hash"),
                                salt = rs.getString("password_salt"),
                                iterations = rs.getInt("password_iterations"),
                            )
                        } else {
                            null
                        }
                    }
                }
        }

    // SEC-1 review: one row per request, bound to the request's handle; earlier codes stay live.
    override suspend fun insertResetCode(
        codeId: UUID,
        userId: UUID,
        requestHash: String,
        codeHash: String,
        expiresAt: Instant,
    ) {
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    "INSERT INTO password_reset_codes (id, user_id, request_hash, code_hash, expires_at) VALUES (?, ?, ?, ?, ?)",
                ).use { statement ->
                    statement.setObject(1, codeId)
                    statement.setObject(2, userId)
                    statement.setString(3, requestHash)
                    statement.setString(4, codeHash)
                    statement.setTimestamp(5, Timestamp.from(expiresAt))
                    statement.executeUpdate()
                }
        }
    }

    // SEC-1: the increment and the read are one statement, so parallel checks serialise on the row
    // lock and each sees its own count (failed_attempts counts every check, right or wrong). Keyed on
    // the request handle only, so checks on another handle never touch this row.
    override suspend fun spendResetAttempt(
        requestHash: String,
        now: Instant,
    ): ResetCodeRecord? =
        dataSource.withConnection { connection ->
            connection
                .prepareStatement(
                    """
                    UPDATE password_reset_codes
                    SET failed_attempts = failed_attempts + 1
                    WHERE request_hash = ?
                      AND consumed_at IS NULL
                      AND expires_at > ?
                    RETURNING id, user_id, code_hash, failed_attempts
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, requestHash)
                    statement.setTimestamp(2, Timestamp.from(now))
                    statement.executeQuery().use { rs ->
                        if (rs.next()) {
                            ResetCodeRecord(
                                id = rs.getObject("id", UUID::class.java),
                                userId = rs.getObject("user_id", UUID::class.java),
                                codeHash = rs.getString("code_hash"),
                                attempts = rs.getInt("failed_attempts"),
                            )
                        } else {
                            null
                        }
                    }
                }
        }

    override suspend fun completeReset(
        codeId: UUID,
        userId: UUID,
        passwordHash: PasswordHash,
    ): Boolean =
        dataSource.withConnection { connection ->
            connection.inTransaction {
                // Consuming the code first under its own condition makes a double submit a no-op. No
                // attempt re-check: the atomic spend already decided this check was in budget, and junk
                // checks on other handles can't move this row's count.
                val consumed =
                    prepareStatement(
                        """
                        UPDATE password_reset_codes
                        SET consumed_at = now()
                        WHERE id = ? AND user_id = ? AND consumed_at IS NULL AND expires_at > now()
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, codeId)
                        statement.setObject(2, userId)
                        statement.executeUpdate() > 0
                    }
                if (!consumed) return@inTransaction false
                // Every other code issued for the account dies with the reset.
                prepareStatement(
                    "UPDATE password_reset_codes SET consumed_at = now() WHERE user_id = ? AND consumed_at IS NULL",
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeUpdate()
                }
                updatePassword(userId, passwordHash)
                revokeSessions(userId, keepAccessTokenHash = null)
                true
            }
        }

    override suspend fun changePassword(
        userId: UUID,
        passwordHash: PasswordHash,
        keepAccessTokenHash: String,
    ) {
        dataSource.withConnection { connection ->
            connection.inTransaction {
                updatePassword(userId, passwordHash)
                // A code requested before the change must not undo it later.
                prepareStatement(
                    "UPDATE password_reset_codes SET consumed_at = now() WHERE user_id = ? AND consumed_at IS NULL",
                ).use { statement ->
                    statement.setObject(1, userId)
                    statement.executeUpdate()
                }
                revokeSessions(userId, keepAccessTokenHash)
            }
        }
    }

    private fun Connection.updatePassword(
        userId: UUID,
        passwordHash: PasswordHash,
    ) {
        prepareStatement(
            """
            UPDATE auth_identities
            SET password_hash = ?, password_salt = ?, password_iterations = ?
            WHERE user_id = ? AND provider = 'email'
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, passwordHash.hash)
            statement.setString(2, passwordHash.salt)
            statement.setInt(3, passwordHash.iterations)
            statement.setObject(4, userId)
            statement.executeUpdate()
        }
    }

    private fun Connection.revokeSessions(
        userId: UUID,
        keepAccessTokenHash: String?,
    ) {
        prepareStatement(
            """
            UPDATE user_sessions
            SET revoked_at = now(),
                $CLEAR_REFRESH_REPLAY_SQL
            WHERE user_id = ?
              AND revoked_at IS NULL
              AND (?::text IS NULL OR access_token_hash <> ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setString(2, keepAccessTokenHash)
            statement.setString(3, keepAccessTokenHash)
            statement.executeUpdate()
        }
        // The session kept on a password change stays signed in, but the refresh token it consumed
        // last (possibly the reason for the change) must not get its tokens back during the grace.
        prepareStatement(
            "UPDATE user_sessions SET $CLEAR_REFRESH_REPLAY_SQL WHERE user_id = ? AND previous_refresh_token_hash IS NOT NULL",
        ).use { statement ->
            statement.setObject(1, userId)
            statement.executeUpdate()
        }
    }
}
