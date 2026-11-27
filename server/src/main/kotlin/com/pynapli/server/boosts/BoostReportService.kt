package com.pynapli.server.boosts

import com.pynapli.server.subscriptions.SubscriptionException
import com.pynapli.shared.network.dto.BoostReportDto
import java.time.Clock
import java.util.UUID

/**
 * The Boost report (G3-B, MONETIZATION_SPEC "Boost result analytics"): what the booster received
 * during their Boost. Owner-only: another person's Boost id answers BOOST_NOT_FOUND (404), the same
 * as an id that never existed. While the Boost runs the counts are live ("so far"); the first read
 * after it ends freezes them, so the report reads the same every time it is reopened.
 */
class BoostReportService(
    private val repository: BoostReportRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun latestReport(userId: UUID): BoostReportDto {
        val boost = repository.findLatestBoost(userId) ?: throw SubscriptionException(BOOST_NOT_FOUND)
        return report(boost)
    }

    suspend fun report(
        userId: UUID,
        activationIdText: String?,
    ): BoostReportDto = report(ownBoost(userId, activationIdText))

    /** The report was shown: it is not offered again on any of the booster's devices. */
    suspend fun markReportSeen(
        userId: UUID,
        activationIdText: String?,
    ): BoostReportDto {
        val boost = ownBoost(userId, activationIdText)
        val now = clock.instant()
        if (!repository.markReportSeen(userId, boost.activationId, now)) throw SubscriptionException(BOOST_NOT_FOUND)
        return report(boost.copy(reportSeenAt = boost.reportSeenAt ?: now))
    }

    private suspend fun ownBoost(
        userId: UUID,
        activationIdText: String?,
    ): BoostReportRow {
        val activationId =
            activationIdText
                ?.trim()
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                ?: throw SubscriptionException(BOOST_NOT_FOUND)
        return repository.findBoost(userId, activationId) ?: throw SubscriptionException(BOOST_NOT_FOUND)
    }

    private suspend fun report(boost: BoostReportRow): BoostReportDto {
        val now = clock.instant()
        val ended = !boost.endsAt.isAfter(now)
        val counts =
            boost.frozenCounts
                ?: if (ended) {
                    repository.freezeReport(
                        activationId = boost.activationId,
                        counts = repository.countResults(boost.userId, boost.startsAt, boost.endsAt),
                        now = now,
                    )
                } else {
                    repository.countResults(boost.userId, boost.startsAt, now)
                }
        return BoostReportDto(
            activationId = boost.activationId.toString(),
            startsAt = boost.startsAt.toString(),
            endsAt = boost.endsAt.toString(),
            active = !ended,
            reportSeen = boost.reportSeenAt != null,
            profileViews = counts.profileViews,
            sparks = counts.sparks,
            likes = counts.likes,
            newConversations = counts.newConversations,
        )
    }

    companion object {
        const val BOOST_NOT_FOUND: String = "BOOST_NOT_FOUND"
    }
}
