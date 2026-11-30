package com.pynapli.server.dependencies

import com.pynapli.server.config.DEV_SAFETY_CONTACT_KEY
import com.pynapli.server.config.ServerConfig
import com.pynapli.server.db.PostgresJobLock
import com.pynapli.server.notifications.NotificationPublisher
import com.pynapli.server.safety.RateLimitService
import com.pynapli.server.safetycheckin.JdbcSafetyCheckInRepository
import com.pynapli.server.safetycheckin.LocalFileSafetyMailer
import com.pynapli.server.safetycheckin.SafetyCheckInAlerts
import com.pynapli.server.safetycheckin.SafetyCheckInService
import com.pynapli.server.safetycheckin.SafetyCheckInWorker
import com.pynapli.server.safetycheckin.SafetyContactCrypto
import com.pynapli.server.safetycheckin.SafetyStatusPageService
import com.pynapli.server.safetycheckin.UnconfiguredSafetyMailer
import javax.sql.DataSource

internal class SafetyCheckInDependencies(
    val service: SafetyCheckInService,
    val statusPageService: SafetyStatusPageService,
    val worker: SafetyCheckInWorker,
)

/**
 * Safety check-in wiring (TRUST_AND_SAFETY_SPEC "Safety check-in"). Mailer selection follows sign-up
 * and reset exactly: the local file mailer only for PYNAPLI_PASSWORD_RESET_MAILER=log with
 * PYNAPLI_ENV=local, otherwise none until a real provider is wired (founder setup). Email contacts are
 * offered only when a mailer is configured, a link host is set, and (outside local/test) the contact
 * key is not the development value; sharing with a linked partner works regardless.
 */
internal fun buildSafetyCheckInDependencies(
    config: ServerConfig,
    dataSource: DataSource,
    notificationPublisher: NotificationPublisher,
    rateLimitService: RateLimitService,
): SafetyCheckInDependencies {
    val repository = JdbcSafetyCheckInRepository(dataSource)
    val crypto =
        SafetyContactCrypto(
            currentVersion = config.safetyContactKeyVersion,
            keys = config.safetyContactOldKeys + (config.safetyContactKeyVersion to config.safetyContactKey),
        )
    val mailer = if (config.usesLocalFileMailer()) LocalFileSafetyMailer() else UnconfiguredSafetyMailer
    val keyAcceptable = config.environment in setOf("local", "test") || config.safetyContactKey != DEV_SAFETY_CONTACT_KEY
    val contactsAvailable = mailer.isConfigured && config.safetyLinkBaseUrl != null && keyAcceptable
    val service =
        SafetyCheckInService(
            repository = repository,
            crypto = crypto,
            notificationPublisher = notificationPublisher,
            rateLimitService = rateLimitService,
            contactsAvailable = contactsAvailable,
        )
    val alerts =
        SafetyCheckInAlerts(
            repository = repository,
            crypto = crypto,
            mailer = mailer,
            notificationPublisher = notificationPublisher,
            linkBaseUrl = config.safetyLinkBaseUrl?.takeIf { contactsAvailable },
            senderName = config.safetySenderName,
        )
    return SafetyCheckInDependencies(
        service = service,
        statusPageService = SafetyStatusPageService(repository),
        // Every 30 s: the grace is 10 minutes, so an alert is at most half a minute late.
        worker = SafetyCheckInWorker(alerts, intervalMillis = 30_000L, jobLock = PostgresJobLock(dataSource)),
    )
}
