package com.pynapli.server.moderation

import com.pynapli.server.db.inTransaction
import java.sql.Connection

internal fun Connection.listReportsWithAudit(
    status: String,
    limit: Int,
    actorId: String,
    reason: String,
    lane: String? = null,
): List<AdminReportRecord> {
    inTransaction {
        insertAdminAuditLog(
            actorId = actorId,
            action = "reports.list",
            targetType = "safety_reports",
            targetId = null,
            reason = reason,
            metadataJson = """{"status":"$status","limit":$limit,"lane":${lane?.let { "\"$it\"" } ?: "null"}}""",
        )
        val reports = selectReports(status, limit, lane)
        commit()
        return reports
    }
}

/**
 * RT-4 (R8) + review: a report is in the severe lane when it reports a minor, threats or non-consensual
 * imagery, from a reporter whose report counted as qualified (its risk event's
 * `qualifiedReporter`; events from before RT-4 carry no flag and count as qualified) or from the system
 * itself (`source = 'system'`, e.g. a severe media-scan flag: a machine report is already qualified). A flood of
 * unqualified "severe" reports therefore sorts by age with everything else, and [lane] (`severe` |
 * `normal`, null for both) makes each lane reachable on its own.
 */
private fun Connection.selectReports(
    status: String,
    limit: Int,
    lane: String?,
): List<AdminReportRecord> =
    prepareStatement(
        """
        WITH ranked AS (
            SELECT sr.*,
                   CASE
                       WHEN sr.category IN ('underage_user', 'harassment_or_threats', 'non_consensual_content')
                            AND sr.source = 'system' THEN 0
                       WHEN sr.category IN ('underage_user', 'harassment_or_threats', 'non_consensual_content')
                            AND EXISTS (
                                SELECT 1
                                FROM account_risk_events e
                                WHERE e.user_id = sr.reported_user_id
                                  AND e.actor_user_id = sr.reporter_user_id
                                  AND e.source = 'report'
                                  AND e.metadata ->> 'reportId' = sr.id::text
                                  AND COALESCE(e.metadata ->> 'qualifiedReporter', 'true') = 'true'
                            ) THEN 0
                       ELSE 1
                   END AS severe_rank
            FROM safety_reports sr
            WHERE (? = 'all' OR sr.status = ?)
        )
        SELECT id,
               reporter_user_id,
               reported_user_id,
               target_type,
               target_id,
               category,
               note,
               source,
               status,
               created_at,
               updated_at,
               reviewed_at,
               evidence_text
        FROM ranked
        WHERE (?::text IS NULL OR (? = 'severe' AND severe_rank = 0) OR (? = 'normal' AND severe_rank = 1))
        ORDER BY
            CASE status
                WHEN 'open' THEN 0
                WHEN 'under_review' THEN 1
                ELSE 2
            END ASC,
            severe_rank ASC,
            created_at ASC,
            id ASC
        LIMIT ?
        """.trimIndent(),
    ).use { statement ->
        statement.setString(1, status)
        statement.setString(2, status)
        statement.setString(3, lane)
        statement.setString(4, lane)
        statement.setString(5, lane)
        statement.setInt(6, limit)
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(rs.toAdminReportRecord())
            }
        }
    }
