package com.pynapli.server.moderation

import java.time.Instant
import java.util.UUID

interface AdminReportRepository {
    /**
     * Reports in [status], severe lane first (RT-4). [lane] `severe` or `normal` lists one lane only;
     * null lists both.
     */
    suspend fun listReports(
        status: String,
        limit: Int,
        actorId: String,
        reason: String,
        lane: String? = null,
    ): List<AdminReportRecord>

    suspend fun updateReportStatus(
        reportId: UUID,
        status: String,
        actorId: String,
        reason: String,
    ): AdminReportActionRecord?

    suspend fun resolveReportAndRemoveMedia(
        reportId: UUID,
        actorId: String,
        reason: String,
    ): AdminReportActionRecord?
}

data class AdminReportRecord(
    val reportId: UUID,
    val reporterUserId: UUID,
    val reportedUserId: UUID,
    val targetType: String,
    val targetId: String?,
    val category: String,
    val note: String?,
    val source: String,
    val status: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val reviewedAt: Instant?,
    // What was reported, captured at report time (e.g. the message text).
    val evidence: String? = null,
)

data class AdminReportActionRecord(
    val reportId: UUID,
    val status: String,
    val actedAt: Instant,
)
