package com.pynapli.server.safetycheckin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/**
 * One plain-text email to a trusted contact. Never logged (address, link and body are all private).
 * [fromName] is the sender display name (PYNAPLI_SAFETY_SENDER_NAME, a founder call).
 */
data class SafetyEmail(
    val to: String,
    val subject: String,
    val body: String,
    val fromName: String = DEFAULT_SAFETY_SENDER_NAME,
)

/** Neutral default sender name: names no app. */
const val DEFAULT_SAFETY_SENDER_NAME = "Check-in"

/**
 * Delivers trusted-contact emails for the safety check-in. Like [com.pynapli.server.auth.SignupMailer],
 * production needs a real email provider (founder setup, docs/PATH_TO_TESTERS.md); until one is wired,
 * contacts are unavailable (`SAFETY_CONTACTS_UNAVAILABLE`) and sharing with a linked partner still works.
 * A provider must send exactly [SafetyEmailWording] with [SafetyEmail.fromName] as the sender name.
 */
interface SafetyMailer {
    val isConfigured: Boolean

    suspend fun send(email: SafetyEmail)
}

/**
 * Local development only: appends each email to the git-ignored `.pynapli-local-mail/safety-mail.txt`
 * (next to the sign-up and reset codes) so the flow, links included, can be exercised without a provider.
 * Never wired outside PYNAPLI_ENV=local. Nothing goes to the server log.
 */
class LocalFileSafetyMailer(
    private val file: File = File(".pynapli-local-mail/safety-mail.txt"),
) : SafetyMailer {
    override val isConfigured: Boolean = true

    override suspend fun send(email: SafetyEmail) {
        withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.appendText(
                buildString {
                    appendLine("=== ${Instant.now()} from=${email.fromName} to=${email.to}")
                    appendLine("Subject: ${email.subject}")
                    appendLine(email.body)
                    appendLine()
                },
            )
        }
    }
}

/** No provider configured: contacts are refused before anything is stored. */
object UnconfiguredSafetyMailer : SafetyMailer {
    override val isConfigured: Boolean = false

    override suspend fun send(email: SafetyEmail) = throw IllegalStateException("No email provider configured")
}

/**
 * Trusted-contact email copy. The sender name is a founder call (PYNAPLI_SAFETY_SENDER_NAME, default
 * "Check-in"). Rules: calm and non-sensational; subjects and the body never name the app, which appears
 * only in the footer line that says why the email came; nothing about what kind of app it is; no
 * location (the link shows a coarse area only when the member chose that for the night); the member's
 * message is one of three presets, never free text; EVERY email carries the status link with its
 * "stop these emails" and "report" options.
 */
object SafetyEmailWording {
    fun inviteSubject(name: String): String = "$name added you as a check-in contact"

    fun overdueSubject(name: String): String = "$name hasn't checked in yet"

    fun resolvedSubject(name: String): String = "$name has checked in"

    fun inviteBody(
        name: String,
        dueLabel: String,
        link: String,
        areaShared: Boolean,
    ): String =
        """
        Hi,

        $name has added you as a check-in contact for tonight. They plan to check in by $dueLabel. If they miss a check-in, you'll get an email.

        You can see their check-in status at any time here:
        $link

        The page shows when they last checked in and when the next check-in is due${if (areaShared) ", and the approximate area they're in (to about 2 km)" else ""}. It stops working when they end their night, and after 12 hours at the latest.

        You don't need to do anything now.
        """.trimIndent() + footer(name, link)

    fun overdueBody(
        name: String,
        dueLabel: String,
        message: String,
        link: String,
    ): String =
        """
        Hi,

        $name planned to check in by $dueLabel and hasn't yet. This often just means their phone is off or out of battery.

        They asked us to pass this on: "$message"

        Their latest status:
        $link

        If you're worried and can't reach them, you can contact local emergency services.

        We'll email you again if they check in.
        """.trimIndent() + footer(name, link)

    fun resolvedBody(
        name: String,
        whenLabel: String,
        link: String,
    ): String =
        """
        Hi,

        Good news: $name checked in at $whenLabel and let us know they're OK.

        You don't need to do anything.
        """.trimIndent() + footer(name, link)

    /** The only place the app is named: why the email came, and how to stop them. */
    private fun footer(
        name: String,
        link: String,
    ): String =
        "\n\n--\nYou're getting this because $name chose you as a check-in contact on Pynapli. " +
            "To stop these emails, or if you don't know $name, open $link and choose an option at the bottom of the page."
}
