package com.pynapli.server.profile

import com.pynapli.server.contactblocks.ContactBlockTokens
import com.pynapli.server.db.lockForTransaction
import com.pynapli.server.safety.riskTierCase
import com.pynapli.shared.profile.ProfileTaxonomies
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.security.SecureRandom
import java.sql.Connection
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * S2-4c deletion fingerprint (founder decision 2026-12-03; PROFILE_SETTINGS_SPEC "Gender change lock").
 * Deleting the account and registering again must not reset the gender lock, so account deletion keeps,
 * for up to [GENDER_LOCK_FINGERPRINT_RETENTION_MONTHS] months, one keyed one-way code per sign-in identifier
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
 * Not linkable to the deleted account by time: a row's `created_at` is the start of the deletion's UTC
 * month and its `expires_at` that plus [GENDER_LOCK_FINGERPRINT_RETENTION_MONTHS] months (never the
 * instant, which would equal `users.deleted_at`), it is written in its own transaction (no shared
 * xmin), and its id is a random UUID.
 *
 * RT-5 D4 (founder decision 2026-12-08): the same row also carries a sealed safety record
 * (V172 `safety_seal`): the account's risk score when it is 50 or more (friction or worse) and the ids
 * of live members who had blocked it. A row is written when the account has a gender OR such a
 * record. The seal is AES-256-GCM under a key derived from the identifier ([DeletionSafetySeal]), so
 * nothing readable links the row to the deleted account; a new account (or a Google / Apple identity
 * linked to a live one) with that identifier opens it, inherits the score as a floor, and the blocks
 * come back, hidden from the blockers' lists ([restoreDeletionSafetyRecord]).
 */
data class GenderLockFingerprint(
    val kind: String,
    val fingerprint: String,
    /**
     * RT-5 D4: the identifier's seal key ([ContactBlockTokens.deletionSealKey], base64url), which opens
     * the row's sealed safety record. Computed from the identifier, never stored.
     */
    val sealKey: String = "",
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
            emailHash?.takeIf { it.isNotBlank() }?.let { add(fingerprint(KIND_EMAIL, it)) }
            emailCanonicalHash?.takeIf { it.isNotBlank() }?.let { add(fingerprint(KIND_EMAIL_CANONICAL, it)) }
            val kind = socialProvider?.trim()?.lowercase()?.takeIf { it in SOCIAL_KINDS }
            if (kind != null && !socialSubject.isNullOrBlank()) {
                add(fingerprint(kind, socialSubject))
            }
        }

    private fun fingerprint(
        kind: String,
        value: String,
    ): GenderLockFingerprint =
        GenderLockFingerprint(
            kind = kind,
            fingerprint = tokens.genderLockFingerprint(kind, value),
            sealKey = DeletionSafetySeal.encodeKey(tokens.deletionSealKey(kind, value)),
        )

    /**
     * Account deletion, in its OWN transaction committed just BEFORE the deletion transaction (so the
     * rows share no transaction id with the deleted account's rows): the fingerprints of every identifier of [userId] (its address and the address's canonical form, live
     * Google / Apple identities, and an email identity's address hash), each with the account's gender.
     * RT-5 D4: each row also carries the account's sealed safety record. Nothing when the account has
     * no valid stored gender and no safety record to carry. Returns how many rows were written.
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
                }?.takeIf { it in ProfileTaxonomies.genderKeys }
        val record = connection.deletionSafetyRecordOf(userId)
        if (gender == null && record == null) return 0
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
                INSERT INTO gender_lock_fingerprints (id, fingerprint, kind, gender, safety_seal, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, $DELETION_MONTH_SQL, $DELETION_MONTH_SQL + make_interval(months => ?))
                ON CONFLICT (kind, fingerprint)
                -- The latest deletion wins, except that a genderless one never erases a locked gender, and
                -- the seal is the merge of the row's unexpired seal and this deletion's record (below).
                DO UPDATE SET gender = COALESCE(EXCLUDED.gender, gender_lock_fingerprints.gender),
                              safety_seal = EXCLUDED.safety_seal,
                              created_at = EXCLUDED.created_at,
                              expires_at = EXCLUDED.expires_at
                """.trimIndent(),
            ).use { statement ->
                for (fingerprint in fingerprints) {
                    // RT-5 D4: an upsert never loses or shrinks a seal. Two accounts can share an
                    // identifier (a canonical-address alias), so a later deletion (a clean alias, or one
                    // with a lower score) merges with the earlier record: the higher score, every blocker.
                    val merged = DeletionSafetyRecord.merge(connection.openStoredSeal(fingerprint), record)
                    // Random, so the id says nothing about when or in what order rows were written.
                    statement.setObject(1, UUID.randomUUID())
                    statement.setString(2, fingerprint.fingerprint)
                    statement.setString(3, fingerprint.kind)
                    statement.setString(4, gender)
                    // Sealed per identifier: each row opens only with its own identifier.
                    statement.setBytes(5, merged?.let { DeletionSafetySeal.seal(fingerprint, it) })
                    statement.setInt(6, GENDER_LOCK_FINGERPRINT_RETENTION_MONTHS)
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

/** Up to 12 months from the start of the deletion's month (founder decision 2026-12-03; PRIVACY_POLICY_DRAFT). */
internal const val GENDER_LOCK_FINGERPRINT_RETENTION_MONTHS = 12

/**
 * The start of the current UTC month, as a timestamptz: a fingerprint's `created_at` (and the base of its
 * `expires_at`). A month, not a day, so the date can't single out the one account deleted on a quiet day,
 * and never the instant, which would join to `users.deleted_at`. Explicitly UTC, so the session's
 * TimeZone setting never moves the boundary.
 */
private const val DELETION_MONTH_SQL = "(date_trunc('month', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC')"

/**
 * Sign-up (inside the account-creating transaction, after the profile row exists), and the first link
 * of a Google / Apple identity: when any of [fingerprints] matches an unexpired row, and the account
 * has no valid gender yet, its gender is set to that row's gender (the newest month's row when several
 * match; an exact identifier before a canonical-address alias in the same month) and a 'restored'
 * change is recorded (changed_by NULL), which uses the one in-app change.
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
              -- RT-5 D4: a row may carry only a safety record; a newer genderless row must never
              -- hide an older gendered one.
              AND glf.gender IS NOT NULL
            -- The newest deletion's month first; in the same month an exact identifier beats an alias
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

/**
 * RT-5 D4: what a deleted account carries into a returning one. [riskScore] is the account's
 * non-decaying risk score, kept only when it is at least [CARRIED_RISK_SCORE_MIN] (friction or worse;
 * below that only the blocks carry), else 0. [blockedBy] are the live members who had blocked it.
 */
internal data class DeletionSafetyRecord(
    val riskScore: Int,
    val blockedBy: Set<UUID>,
) {
    companion object {
        /** The higher score and every blocker of [a] and [b]; null when both are. */
        fun merge(
            a: DeletionSafetyRecord?,
            b: DeletionSafetyRecord?,
        ): DeletionSafetyRecord? {
            if (a == null) return b
            if (b == null) return a
            return DeletionSafetyRecord(riskScore = maxOf(a.riskScore, b.riskScore), blockedBy = a.blockedBy + b.blockedBy)
        }
    }
}

/**
 * RT-5 D4: the unexpired safety record already sealed on [fingerprint]'s row, opened with the same
 * identifier's key (the deleting account holds the identifier, so it derives the same key), or null.
 * Under a transaction lock on the identifier (the row may not exist yet), so a concurrent deletion on
 * the same identifier waits for this merge to commit and then merges with it.
 */
private fun Connection.openStoredSeal(fingerprint: GenderLockFingerprint): DeletionSafetyRecord? {
    lockForTransaction(DELETION_SEAL_LOCK_NAMESPACE, "${fingerprint.kind}:${fingerprint.fingerprint}")
    return prepareStatement(
        """
        SELECT safety_seal
        FROM gender_lock_fingerprints
        WHERE kind = ? AND fingerprint = ? AND expires_at > now() AND safety_seal IS NOT NULL
        """.trimIndent(),
    ).use { statement ->
        statement.setString(1, fingerprint.kind)
        statement.setString(2, fingerprint.fingerprint)
        statement.executeQuery().use { rs -> if (rs.next()) DeletionSafetySeal.open(fingerprint, rs.getBytes(1)) else null }
    }
}

private const val DELETION_SEAL_LOCK_NAMESPACE = "deletion-seal"

/** Friction or worse (safety riskTierCase): a lower score is not carried. */
internal const val CARRIED_RISK_SCORE_MIN = 50

/** The risk event a carried score writes. No fingerprint and no dead id in it. */
internal const val DELETION_SAFETY_RISK_SOURCE = "deletion_fingerprint"
internal const val DELETION_SAFETY_RISK_REASON = "deletion_fingerprint.restored"

/** [userId]'s safety record at deletion, or null when there is nothing to carry. */
private fun Connection.deletionSafetyRecordOf(userId: UUID): DeletionSafetyRecord? {
    // Only the part of the score that never decays: rate-limit points don't follow anyone.
    val score =
        prepareStatement(
            "SELECT GREATEST(0, score - LEAST(decayable_points, score)) FROM account_risk_states WHERE user_id = ?",
        ).use { statement ->
            statement.setObject(1, userId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
    val blockedBy =
        prepareStatement(
            """
            SELECT DISTINCT b.blocker_user_id
            FROM user_blocks b
            JOIN users u ON u.id = b.blocker_user_id
            WHERE b.blocked_user_id = ?
              AND b.blocker_user_id <> ?
              AND u.deleted_at IS NULL
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setObject(2, userId)
            statement.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getObject(1, UUID::class.java)) } }
        }
    val carriedScore = if (score >= CARRIED_RISK_SCORE_MIN) score.coerceAtMost(100) else 0
    if (carriedScore == 0 && blockedBy.isEmpty()) return null
    return DeletionSafetyRecord(riskScore = carriedScore, blockedBy = blockedBy)
}

/**
 * RT-5 D4. Sign-up (inside the account-creating transaction), and the link of a Google / Apple
 * identity to a live account (an evasion path, so it applies there too): opens every unexpired sealed
 * record one of [fingerprints] matches. The highest carried score becomes the account's score and its
 * admin floor, so photo or age verification can't launder it (GREATEST: never lowers a live account),
 * with one `account_risk_events` row. Each still-live blocker blocks the account again
 * (`carried = true`, hidden from the blocker's list); blockers deleted since are ignored. Silent, like
 * the gender restore. Returns what was applied, or null.
 */
internal fun Connection.restoreDeletionSafetyRecord(
    userId: UUID,
    fingerprints: List<GenderLockFingerprint>,
): DeletionSafetyRecord? {
    if (fingerprints.isEmpty()) return null
    val byKey = fingerprints.associateBy { it.kind to it.fingerprint }
    val opened =
        prepareStatement(
            """
            SELECT glf.kind, glf.fingerprint, glf.safety_seal
            FROM gender_lock_fingerprints glf
            JOIN unnest(?::text[], ?::text[]) AS f(kind, fingerprint)
              ON f.kind = glf.kind AND f.fingerprint = glf.fingerprint
            WHERE glf.expires_at > now()
              AND glf.safety_seal IS NOT NULL
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, createArrayOf("text", fingerprints.map { it.kind }.toTypedArray()))
            statement.setArray(2, createArrayOf("text", fingerprints.map { it.fingerprint }.toTypedArray()))
            statement.executeQuery().use { rs ->
                val records = mutableListOf<DeletionSafetyRecord>()
                while (rs.next()) {
                    val fingerprint = byKey[rs.getString(1) to rs.getString(2)] ?: continue
                    DeletionSafetySeal.open(fingerprint, rs.getBytes(3))?.let(records::add)
                }
                records
            }
        }
    if (opened.isEmpty()) return null
    val record =
        DeletionSafetyRecord(
            riskScore = opened.maxOf { it.riskScore },
            blockedBy = opened.flatMapTo(linkedSetOf()) { it.blockedBy },
        )
    if (record.riskScore >= CARRIED_RISK_SCORE_MIN) applyCarriedRiskScore(userId, record.riskScore)
    if (record.blockedBy.isNotEmpty()) {
        prepareStatement(
            """
            INSERT INTO user_blocks (id, blocker_user_id, blocked_user_id, reason, carried)
            SELECT gen_random_uuid(), u.id, ?, NULL, true
            FROM users u
            WHERE u.id = ANY (?::uuid[])
              AND u.id <> ?
              AND u.deleted_at IS NULL
            ON CONFLICT (blocker_user_id, blocked_user_id) DO NOTHING
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setArray(2, createArrayOf("uuid", record.blockedBy.toTypedArray()))
            statement.setObject(3, userId)
            statement.executeUpdate()
        }
    }
    return record
}

private fun Connection.applyCarriedRiskScore(
    userId: UUID,
    carriedScore: Int,
) {
    val merged = "GREATEST(account_risk_states.score, EXCLUDED.score)"
    val (scoreAfter, tierAfter) =
        prepareStatement(
            """
            WITH payload AS (SELECT ?::uuid AS user_id, ?::integer AS score)
            INSERT INTO account_risk_states (user_id, score, tier, admin_floor_score, decayable_points, last_event_at, updated_at)
            SELECT payload.user_id, payload.score, ${riskTierCase("payload.score")}, payload.score, 0, now(), now()
            FROM payload
            ON CONFLICT (user_id) DO UPDATE
            SET score = $merged,
                tier = ${riskTierCase(merged)},
                admin_floor_score = GREATEST(COALESCE(account_risk_states.admin_floor_score, 0), EXCLUDED.admin_floor_score),
                last_event_at = now(),
                updated_at = now()
            RETURNING score, tier
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, userId)
            statement.setInt(2, carriedScore)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1) to rs.getString(2)
            }
        }
    prepareStatement(
        """
        INSERT INTO account_risk_events (id, user_id, actor_user_id, source, reason, delta, score_after, tier_after, metadata)
        VALUES (?, ?, NULL, ?, ?, ?, ?, ?, '{}'::jsonb)
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, UUID.randomUUID())
        statement.setObject(2, userId)
        statement.setString(3, DELETION_SAFETY_RISK_SOURCE)
        statement.setString(4, DELETION_SAFETY_RISK_REASON)
        statement.setInt(5, carriedScore)
        statement.setInt(6, scoreAfter)
        statement.setString(7, tierAfter)
        statement.executeUpdate()
    }
}

/**
 * RT-5 D4: the seal of a deletion fingerprint's safety record, in the pattern of
 * auth/social/SocialTokenSeal: AES-256-GCM, a fresh 96-bit nonce per seal, output nonce || ciphertext+tag.
 * The key is the identifier's [GenderLockFingerprint.sealKey] (HMAC(K2, "deletion-seal:kind:value")),
 * and the associated data binds the blob to its kind and fingerprint, so a seal opens only on its own
 * row and only with its own identifier. Payload: "v1|score|uuid,uuid,...|" padded with spaces to a
 * whole [PAD_BUCKET]. Nothing here logs.
 */
internal object DeletionSafetySeal {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val VERSION = "v1"

    // About 25 blockers per bucket (a UUID and its comma are 37 characters).
    private const val PAD_BUCKET = 1024
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encodeKey(key: ByteArray): String = encoder.encodeToString(key)

    fun seal(
        fingerprint: GenderLockFingerprint,
        record: DeletionSafetyRecord,
    ): ByteArray {
        val content = "$VERSION|${record.riskScore}|${record.blockedBy.joinToString(",")}|"
        // Padded to a whole bucket, so the blob's length doesn't tell how many members had blocked.
        val padded = (content.length + PAD_BUCKET - 1) / PAD_BUCKET * PAD_BUCKET
        val payload = content.padEnd(padded, ' ')
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyOf(fingerprint), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(associatedData(fingerprint))
        return nonce + cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
    }

    /** The record, or null when [sealed] was not sealed for this identifier (or is malformed). */
    fun open(
        fingerprint: GenderLockFingerprint,
        sealed: ByteArray?,
    ): DeletionSafetyRecord? {
        if (sealed == null || sealed.size <= NONCE_BYTES + TAG_BITS / 8 || fingerprint.sealKey.isEmpty()) return null
        val payload =
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, keyOf(fingerprint), GCMParameterSpec(TAG_BITS, sealed.copyOfRange(0, NONCE_BYTES)))
                cipher.updateAAD(associatedData(fingerprint))
                cipher.doFinal(sealed.copyOfRange(NONCE_BYTES, sealed.size)).toString(Charsets.UTF_8)
            } catch (_: GeneralSecurityException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            } catch (_: ProviderException) {
                return null
            }
        val parts = payload.split("|")
        if (parts.size != 4 || parts[0] != VERSION) return null
        val score = parts[1].toIntOrNull()?.coerceIn(0, 100) ?: return null
        val blockedBy =
            parts[2]
                .split(",")
                .filter { it.isNotBlank() }
                .mapNotNullTo(linkedSetOf()) { runCatching { UUID.fromString(it) }.getOrNull() }
        return DeletionSafetyRecord(riskScore = score, blockedBy = blockedBy)
    }

    private fun keyOf(fingerprint: GenderLockFingerprint): SecretKeySpec = SecretKeySpec(decoder.decode(fingerprint.sealKey), "AES")

    private fun associatedData(fingerprint: GenderLockFingerprint): ByteArray = "deletion-seal:${fingerprint.kind}:${fingerprint.fingerprint}".toByteArray(Charsets.UTF_8)
}
