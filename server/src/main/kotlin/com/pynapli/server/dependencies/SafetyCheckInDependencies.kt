package com.pynapli.server.dependencies

import com.pynapli.server.db.PostgresJobLock
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safetycheckin.JdbcSafetyCheckInRepository
import com.pynapli.server.safetycheckin.SafetyCheckInAlerts
import com.pynapli.server.safetycheckin.SafetyCheckInService
import com.pynapli.server.safetycheckin.SafetyCheckInWorker
import javax.sql.DataSource

internal class SafetyCheckInDependencies(
    val service: SafetyCheckInService,
    val worker: SafetyCheckInWorker,
)

/** Safety check-in wiring (TRUST_AND_SAFETY_SPEC "Safety check-in"). In-app only: no mailer, no keys. */
internal fun buildSafetyCheckInDependencies(
    dataSource: DataSource,
    notificationPublisher: NotificationPublisher,
    rateLimitService: RateLimitService,
): SafetyCheckInDependencies {
    val repository = JdbcSafetyCheckInRepository(dataSource)
    return SafetyCheckInDependencies(
        service = SafetyCheckInService(repository = repository, notificationPublisher = notificationPublisher, rateLimitService = rateLimitService),
        // Every 30 s: the grace is 10 minutes, so an alert is at most half a minute late.
        worker =
            SafetyCheckInWorker(
                SafetyCheckInAlerts(repository = repository, notificationPublisher = notificationPublisher),
                intervalMillis = 30_000L,
                jobLock = PostgresJobLock(dataSource),
            ),
    )
}
