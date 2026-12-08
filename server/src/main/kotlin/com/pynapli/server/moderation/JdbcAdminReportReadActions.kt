package com.pynapli.server.moderation

import com.pynapli.server.db.inTransaction
import java.sql.Connection

internal fun Connection.listReportsWithAudit(
    status: String,
    limit: Int,
    actorId: String,
    reason: String,
): List<AdminReportRecord> {
    inTransaction {
        insertAdminAuditLog(
            actorId = actorId,
            action = "reports.list",
            targetType = "safety_reports",
            targetId = null,
            reason = reason,
            metadataJson = """{"status":"$status","limit":$limit}""",
        )
        val reports = selectReports(status, limit)
        commit()
        return reports
    }
}

private fun Connection.selectReports(
    status: String,
    limit: Int,
): List<AdminReportRecord> =
    prepareStatement(
        """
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
        FROM safety_reports
        WHERE (? = 'all' OR status = ?)
        ORDER BY
            CASE status
                WHEN 'open' THEN 0
                WHEN 'under_review' THEN 1
                ELSE 2
            END ASC,
            -- RT-4 (R8): severe reports (a minor, threats, non-consensual imagery) are urgent: first in
            -- their status, from any reporter, qualified for risk points or not.
            CASE WHEN category IN ('underage_user', 'harassment_or_threats', 'non_consensual_content') THEN 0 ELSE 1 END ASC,
            created_at ASC,
            id ASC
        LIMIT ?
        """.trimIndent(),
    ).use { statement ->
        statement.setString(1, status)
        statement.setString(2, status)
        statement.setInt(3, limit)
        statement.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(rs.toAdminReportRecord())
            }
        }
    }
