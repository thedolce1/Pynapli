package com.pynapli.server.auth

import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

/**
 * SEC-1 review: tells the account's own inbox when its typed password approved a data export or the
 * account's deletion, so an owner whose password was phished hears about it. Sent through the reset
 * mailer, the same way as the sign-in-method notice (SocialAuthService): best effort, off the request
 * path, never throws, logs the exception type only (never the address).
 *
 * The address is the one the step-up just checked ([AuthService.requireRecentAuthentication] returns
 * it only when a typed password was verified), so the notice goes to an inbox that hashes to the
 * account. A step-up satisfied by a fresh Google/Apple sign-in returns no address, so nothing is sent.
 */
class AccountSecurityNotices(
    private val mailer: PasswordResetMailer?,
    private val launchBackground: (suspend () -> Unit) -> Unit,
) {
    fun sendLater(
        verifiedAddress: String?,
        notice: AccountSecurityNotice,
    ) {
        val address = verifiedAddress?.takeIf { it.isNotBlank() } ?: return
        val delivery = mailer?.takeIf { it.isConfigured } ?: return
        launchBackground {
            try {
                delivery.sendAccountSecurityNotice(address, notice)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn("Account security notice could not be sent ({})", error.javaClass.simpleName)
            }
        }
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(AccountSecurityNotices::class.java)
    }
}
