package com.pynapli.server.safetycheckin

import java.time.Clock
import java.util.Locale

/** What a trusted contact sees on `/safety/{token}`. Never the member's account, profile or exact location. */
internal data class SafetyStatusView(
    val name: String,
    val status: SafetyStatus,
    val lastCheckInLabel: String,
    val dueLabel: String,
    val areaLabel: String?,
)

/** The three answers the page can give for a token. */
internal sealed interface SafetyPage {
    /** A live night and a contact still sharing it: the status. */
    data class Live(
        val view: SafetyStatusView,
    ) : SafetyPage

    /**
     * The link exists and the contact hasn't stopped it, but the night ended (or the member stopped
     * sharing with them): no status, only the stop and report options, which keep working until the
     * night is purged.
     */
    data class Ended(
        val name: String,
    ) : SafetyPage

    /** Malformed, unknown or purged, or the contact already stopped or reported it. */
    data object NotFound : SafetyPage
}

/** Which "stop" the contact chose. */
enum class SafetyUnsubscribeScope {
    /** Stop emails from this member (they can't add the address again). */
    ThisPerson,

    /** Never email check-ins to this address again, from anyone (keyed hash, survives purge and deletion). */
    Everyone,
}

/**
 * The public status page behind each contact's link (TRUST_AND_SAFETY_SPEC "Safety check-in"). The
 * status shows only while the night is live; the stop and report options keep working on any link
 * that still exists (until the 24 h purge), so a contact can always opt out of an email they received.
 */
class SafetyStatusPageService internal constructor(
    private val repository: SafetyCheckInRepository,
    private val clock: Clock = Clock.systemUTC(),
) {
    internal suspend fun page(token: String): SafetyPage {
        val link = existingLink(token) ?: return SafetyPage.NotFound
        if (link.unsubscribed || link.reported) return SafetyPage.NotFound
        val share = link.share
        if (link.revoked || !share.isLive(clock.instant())) return SafetyPage.Ended(share.displayName)
        return SafetyPage.Live(statusView(share))
    }

    /** The live status, or null when the page would not show one. */
    internal suspend fun view(token: String): SafetyStatusView? = (page(token) as? SafetyPage.Live)?.view

    suspend fun unsubscribe(
        token: String,
        scope: SafetyUnsubscribeScope = SafetyUnsubscribeScope.ThisPerson,
    ): Boolean {
        existingLink(token) ?: return false
        return repository.unsubscribe(SafetyContactCrypto.tokenHash(token), clock.instant(), everyone = scope == SafetyUnsubscribeScope.Everyone)
    }

    suspend fun report(token: String): Boolean {
        val link = existingLink(token) ?: return false
        if (link.reported) return false
        val reported = repository.report(SafetyContactCrypto.tokenHash(token), clock.instant())
        // The share id only, never the token, name or address. The durable record is the moderation row.
        if (reported) logger.warn("Safety check-in link reported as unwanted or abusive: share {}", link.share.id)
        return reported
    }

    private suspend fun statusView(share: SafetyShareRecord): SafetyStatusView {
        val now = clock.instant()
        val zone = share.zone
        val area =
            if (share.shareArea) {
                repository.findArea(share.userId)?.let(::areaLabel) ?: "Not available right now"
            } else {
                null
            }
        return SafetyStatusView(
            name = share.displayName,
            status = SafetyStatus.of(share.checkInDueAt, now),
            lastCheckInLabel = SafetyCheckInRules.timeLabel(share.lastCheckInAt, zone),
            dueLabel = SafetyCheckInRules.timeLabel(share.checkInDueAt, zone),
            areaLabel = area,
        )
    }

    /** Any link that still exists (not purged), whatever its state. */
    private suspend fun existingLink(token: String): SafetyLinkView? {
        if (!SafetyContactCrypto.looksLikeToken(token)) return null
        return repository.findLink(SafetyContactCrypto.tokenHash(token))
    }

    private companion object {
        val logger = org.slf4j.LoggerFactory.getLogger(SafetyStatusPageService::class.java)
    }
}

/** The area line: the city at city precision, else the 2 km zone centre. No time, no exact point. */
internal fun areaLabel(area: SafetyArea): String =
    when {
        area.cityOnly && area.city != null -> "In ${area.city} (area shared tonight)"
        area.cityOnly -> "In their city (area shared tonight)"
        else -> String.format(Locale.ROOT, "Within about 2 km of %.2f, %.2f (area shared tonight)", area.latitude, area.longitude)
    }

/** Minimal, script-free HTML for the status page. Every member-supplied string is escaped. */
internal object SafetyStatusHtml {
    fun status(
        view: SafetyStatusView,
        token: String,
    ): String {
        val name = escape(view.name)
        val (badge, line) =
            when (view.status) {
                SafetyStatus.Ok -> "OK" to "$name checked in at ${escape(view.lastCheckInLabel)}."
                SafetyStatus.Due -> "Check-in due" to "$name's check-in was due at ${escape(view.dueLabel)}. They have a few minutes' grace."
                SafetyStatus.Overdue ->
                    "Overdue" to
                        "$name hasn't checked in since ${escape(view.lastCheckInLabel)}. Their check-in was due at ${escape(view.dueLabel)}. " +
                        "This often just means their phone is off or out of battery. If you're worried and can't reach them, you can contact local emergency services."
            }
        val area = view.areaLabel?.let { "<p><strong>Area:</strong> ${escape(it)}</p>" }.orEmpty()
        val next =
            if (view.status == SafetyStatus.Ok) "<p><strong>Next check-in due:</strong> ${escape(view.dueLabel)}</p>" else ""
        return page(
            title = "Check-in status",
            body =
                """
                <p class="badge badge-${view.status.wire}">$badge</p>
                <h1>$name</h1>
                <p>$line</p>
                <p><strong>Last check-in:</strong> ${escape(view.lastCheckInLabel)}</p>
                $next
                $area
                <p class="muted">Reload this page to see the latest status. It stops showing a status when $name ends their night.</p>
                """.trimIndent() + stopForms(view.name, token),
        )
    }

    /** A link whose night is over: no status, but the contact can still opt out or report. */
    fun ended(
        name: String,
        token: String,
    ): String =
        page(
            title = "Check-in ended",
            body =
                """
                <h1>This check-in has ended</h1>
                <p>${escape(name)}'s night is over, or they stopped sharing it with you. There's nothing to do.</p>
                """.trimIndent() + stopForms(name, token),
        )

    private fun stopForms(
        name: String,
        token: String,
    ): String {
        val safeName = escape(name)
        val safeToken = escape(token)
        return "\n" +
            """
            <hr>
            <form method="post" action="/safety/$safeToken/unsubscribe">
              <button type="submit">Stop emails from $safeName</button>
            </form>
            <form method="post" action="/safety/$safeToken/unsubscribe-all">
              <button type="submit">Never email me check-ins again</button>
            </form>
            <form method="post" action="/safety/$safeToken/report">
              <button type="submit" class="link">I don't know this person / report abuse</button>
            </form>
            """.trimIndent()
    }

    fun notFound(): String =
        page(
            title = "Link not available",
            body =
                """
                <h1>This link isn't available</h1>
                <p>It may have expired, or it was turned off.</p>
                """.trimIndent(),
        )

    fun unsubscribed(scope: SafetyUnsubscribeScope): String =
        page(
            title = "Emails stopped",
            body =
                when (scope) {
                    SafetyUnsubscribeScope.ThisPerson ->
                        """
                        <h1>You won't get these emails any more</h1>
                        <p>This link is now turned off, and this person can't add your address as a check-in contact again.</p>
                        """.trimIndent()
                    SafetyUnsubscribeScope.Everyone ->
                        """
                        <h1>You won't get check-in emails from us again</h1>
                        <p>This link is now turned off, and nobody can add your address as a check-in contact.</p>
                        """.trimIndent()
                },
        )

    fun reported(): String =
        page(
            title = "Thanks for telling us",
            body =
                """
                <h1>Thanks for telling us</h1>
                <p>This link is now turned off, this person can't email you again, and our team will review what happened.</p>
                """.trimIndent(),
        )

    private fun page(
        title: String,
        body: String,
    ): String =
        """
        <!doctype html>
        <html lang="en">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta name="robots" content="noindex, nofollow">
        <meta name="referrer" content="no-referrer">
        <title>Pynapli · ${escape(title)}</title>
        <style>
        body{margin:0;background:#f7f5f2;color:#1d1b18;font:16px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif}
        main{max-width:32rem;margin:0 auto;padding:2rem 1rem}
        h1{font-size:1.5rem;margin:.25rem 0 1rem}
        .badge{display:inline-block;margin:0;padding:.2rem .7rem;border-radius:999px;font-weight:600;font-size:.9rem}
        .badge-ok{background:#dff3e4;color:#14532d}
        .badge-due{background:#fff3cd;color:#664d03}
        .badge-overdue{background:#fde2e1;color:#7f1d1d}
        .muted{color:#5f5a53;font-size:.9rem}
        hr{border:0;border-top:1px solid #ddd6cc;margin:1.5rem 0}
        form{margin:.5rem 0}
        button{font:inherit;padding:.6rem 1rem;border-radius:.5rem;border:1px solid #bdb5aa;background:#fff;color:#1d1b18;cursor:pointer}
        button.link{border:0;background:none;padding:0;text-decoration:underline;color:#5f5a53}
        footer{margin-top:2rem;color:#5f5a53;font-size:.8rem}
        @media (prefers-color-scheme: dark){
        body{background:#151412;color:#eeeae4}
        .muted,footer,button.link{color:#b4ada3}
        button{background:#23211e;color:#eeeae4;border-color:#4a453f}
        hr{border-top-color:#3a3631}
        }
        </style>
        </head>
        <body>
        <main>
        $body
        <footer>Pynapli check-in</footer>
        </main>
        </body>
        </html>
        """.trimIndent()

    fun escape(value: String): String =
        buildString(value.length) {
            value.forEach { char ->
                when (char) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    else -> append(char)
                }
            }
        }
}
