package com.pynapli.server.profile

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.shared.profile.ProfileTaxonomies
import java.sql.Connection
import java.util.UUID

/**
 * S2-4c deletion fingerprint (founder decision 2026-12-03; PROFILE_SETTINGS_SPEC "Gender change lock").
 * Deleting the account and registering again must not reset the gender lock, so account deletion keeps,
 * for [GENDER_LOCK_FINGERPRINT_RETENTION_DAYS] days, one keyed one-way code per sign-in identifier
 * together with the deleted account's gender (V154 `gender_lock_fingerprints`, no user id). A new
 * account whose email address or Google / Apple sign-in matches an unexpired row starts with that
 * gender, recorded as a 'restored' change, which uses the one in-app change.
 *
 * The inputs are what the server still has at deletion: `users.email_hash` (the SHA-256 of the
 * normalised address; the raw address is never stored), `users.email_canonical_hash` (V155: the SHA-256
 * of its canonical form, auth.security.canonicalEmail, so `+tag` and Gmail-dot aliases of one mailbox
 * match; NULL for accounts made before V155) and the provider subject. The code is
 * [ContactBlockTokens.genderLockFingerprint] (K2, "gender-lock:" prefix). Fingerprints are never
 * returned by an API and never logged.
 *
 * Not linkable to the deleted account by time: a row's `created_at` is the UTC day of the deletion and
 * its `expires_at` that day plus [GENDER_LOCK_FINGERPRINT_RETENTION_DAYS] (never the instant, which
 * would equal `users.deleted_at`), and its id is a random UUID.
 */
data class GenderLockFingerprint(
    val kind: String,
    val fingerprint: String,
)

class GenderLockFingerprints(
    private val tokens: ContactBlockTokens,
) {
    /**
     * The fingerprints of an account's identifiers: its address ([emailHash]), the address's canonical
     * form ([emailCanonicalHash], auth.security.canonicalEmailHash) and a Google / Apple subject.
     */
    fun of(
        emailHash: String?,
        socialProvider: String? = null,
        socialSubject: String? = null,
        emailCanonicalHash: String? = null,
    ): List<GenderLockFingerprint> =
        buildList {
            emailHash?.takeIf { it.isNotBlank() }?.let { add(GenderLockFingerprint(KIND_EMAIL, tokens.genderLockFingerprint(KIND_EMAIL, it))) }
            emailCanonicalHash?.takeIf { it.isNotBlank() }?.let {
                add(GenderLockFingerprint(KIND_EMAIL_CANONICAL, tokens.genderLockFingerprint(KIND_EMAIL_CANONICAL, it)))
            }
            val kind = socialProvider?.trim()?.lowercase()?.takeIf { it in SOCIAL_KINDS }
            if (kind != null && !socialSubject.isNullOrBlank()) {
                add(GenderLockFingerprint(kind, tokens.genderLockFingerprint(kind, socialSubject)))
            }
        }

    /**
     * Account deletion, inside its transaction and BEFORE the identifiers are anonymised: the
     * fingerprints of every identifier of [userId] (its address and the address's canonical form, live
     * Google / Apple identities, and an email identity's address hash), each with the account's gender. Nothing when the account
     * has no valid stored gender. Returns how many rows were written.
     */
    internal fun storeForDeletedAccount(
        connection: Connection,
        userId: UUID,
    ): Int {
        val gender =
            connection
                .prepareStatement("SELECT gender FROM profiles WHERE user_id = ?")
                .use { statement ->
                    statement.setObject(1, userId)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                }?.takeIf { it in ProfileTaxonomies.genderKeys } ?: return 0
        val fingerprints = linkedSetOf<GenderLockFingerprint>()
        connection
            .prepareStatement("SELECT email_hash, email_canonical_hash FROM users WHERE id = ?")
            .use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    if (rs.next()) fingerprints.addAll(of(emailHash = rs.getString(1), emailCanonicalHash = rs.getString(2)))
                }
            }
        connection
            .prepareStatement(
                "SELECT provider, provider_subject FROM auth_identities WHERE user_id = ? AND provider_subject NOT LIKE 'deleted:%'",
            ).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs ->
                    while (rs.next()) {
                        val provider = rs.getString("provider")
                        val subject = rs.getString("provider_subject")
                        // An email identity's subject is the address hash (JdbcAuthUserActions).
                        val found = if (provider == KIND_EMAIL) of(emailHash = subject) else of(null, provider, subject)
                        fingerprints.addAll(found)
                    }
                }
            }
        if (fingerprints.isEmpty()) return 0
        connection
            .prepareStatement(
                """
                INSERT INTO gender_lock_fingerprints (id, fingerprint, kind, gender, created_at, expires_at)
                VALUES (?, ?, ?, ?, $DELETION_DAY_SQL, $DELETION_DAY_SQL + make_interval(days => ?))
                ON CONFLICT (kind, fingerprint)
                DO UPDATE SET gender = EXCLUDED.gender, created_at = EXCLUDED.created_at, expires_at = EXCLUDED.expires_at
                """.trimIndent(),
            ).use { statement ->
                for (fingerprint in fingerprints) {
                    // Random, so the id says nothing about when or in what order rows were written.
                    statement.setObject(1, UUID.randomUUID())
                    statement.setString(2, fingerprint.fingerprint)
                    statement.setString(3, fingerprint.kind)
                    statement.setString(4, gender)
                    statement.setInt(5, GENDER_LOCK_FINGERPRINT_RETENTION_DAYS)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
        return fingerprints.size
    }

    companion object {
        const val KIND_EMAIL = "email"
        const val KIND_EMAIL_CANONICAL = "email_canonical"
        private val SOCIAL_KINDS = setOf("google", "apple")
    }
}

/** 12 months (founder decision 2026-12-03; PRIVACY_POLICY_DRAFT retention). */
internal const val GENDER_LOCK_FINGERPRINT_RETENTION_DAYS = 365

/**
 * The start of the current UTC day, as a timestamptz: a fingerprint's `created_at` (and the base of its
 * `expires_at`), so neither can be joined to the deleted account's `users.deleted_at`. Explicitly UTC,
 * so the session's TimeZone setting never moves the day boundary.
 */
private const val DELETION_DAY_SQL = "(date_trunc('day', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')"

/**
 * Sign-up (inside the account-creating transaction, after the profile row exists), and the first link
 * of a Google / Apple identity: when any of [fingerprints] matches an unexpired row, and the account
 * has no valid gender yet, its gender is set to that row's gender (the newest day's row when several
 * match; an exact identifier before a canonical-address alias on the same day) and a 'restored' change is recorded (changed_by NULL), which uses the one in-app change.
 * Returns the restored gender, or null.
 */
internal fun Connection.restoreLockedGender(
    userId: UUID,
    fingerprints: List<GenderLockFingerprint>,
): String? {
    if (fingerprints.isEmpty()) return null
    val restored =
        prepareStatement(
            """
            SELECT glf.gender
            FROM gender_lock_fingerprints glf
            JOIN unnest(?::text[], ?::text[]) AS f(kind, fingerprint)
              ON f.kind = glf.kind AND f.fingerprint = glf.fingerprint
            WHERE glf.expires_at > now()
            -- The newest deletion's day first; on the same day an exact identifier beats an alias
            -- (email_canonical), then a fixed order, so the answer never depends on the plan.
            ORDER BY glf.created_at DESC, (glf.kind = 'email_canonical') ASC, glf.kind ASC, glf.gender ASC
            LIMIT 1
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, createArrayOf("text", fingerprints.map { it.kind }.toTypedArray()))
            statement.setArray(2, createArrayOf("text", fingerprints.map { it.fingerprint }.toTypedArray()))
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }?.takeIf { it in ProfileTaxonomies.genderKeys } ?: return null
    // Row-locked like every gender write; a missing profile or a gender already set restores nothing.
    val profile =
        prepareStatement("SELECT gender FROM profiles WHERE user_id = ? FOR UPDATE").use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs -> if (rs.next()) LockedProfileGender(rs.getString(1)) else null }
        } ?: return null
    if (!ProfileTaxonomies.needsGender(profile.gender)) return null
    prepareStatement("UPDATE profiles SET gender = ?, updated_at = now() WHERE user_id = ?").use { statement ->
        statement.setString(1, restored)
        statement.setObject(2, userId)
        statement.executeUpdate()
    }
    prepareStatement(
        "INSERT INTO profile_gender_changes (user_id, from_gender, to_gender, source, changed_by) VALUES (?, NULL, ?, ?, NULL)",
    ).use { statement ->
        statement.setObject(1, userId)
        statement.setString(2, restored)
        statement.setString(3, GENDER_SOURCE_RESTORED)
        statement.executeUpdate()
    }
    return restored
}

private class LockedProfileGender(
    val gender: String?,
)
