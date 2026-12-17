package com.pynapli.server.notifications

import com.google.auth.oauth2.GoogleCredentials
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.AndroidConfig
import com.google.firebase.messaging.ApnsConfig
import com.google.firebase.messaging.Aps
import com.google.firebase.messaging.ApsAlert
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingException
import com.google.firebase.messaging.Message
import com.pynapli.server.config.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

class FirebaseAdminPushNotificationSender private constructor(
    private val firebaseApp: FirebaseApp,
) : PushNotificationSender {
    private val logger = LoggerFactory.getLogger(FirebaseAdminPushNotificationSender::class.java)

    override suspend fun send(
        target: PushDeliveryTarget,
        notification: NotificationDeliveryRecord,
    ): PushSendResult =
        withContext(Dispatchers.IO) {
            val message = fcmMessageFor(target, notification)

            runCatching {
                FirebaseMessaging.getInstance(firebaseApp).send(message)
            }.fold(
                onSuccess = { messageId ->
                    logger.info(
                        "FCM accepted notification={} kind={} platform={} device={} messageId={}",
                        notification.notificationId,
                        notification.kind,
                        target.platform,
                        target.deviceId,
                        messageId,
                    )
                    PushSendResult.accepted()
                },
                onFailure = { error ->
                    if (error is FirebaseMessagingException) {
                        error.toPushSendResult()
                    } else {
                        PushSendResult.retryableFailure(error.message ?: error::class.simpleName.orEmpty())
                    }
                },
            )
        }

    private fun FirebaseMessagingException.toPushSendResult(): PushSendResult {
        val code = messagingErrorCode?.name ?: errorCode?.name ?: "UNKNOWN"
        val message = "$code: ${this.message ?: "FCM delivery failed."}"
        return if (code in terminalErrorCodes) {
            PushSendResult.terminalFailure(message)
        } else {
            PushSendResult.retryableFailure(message)
        }
    }

    companion object {
        private const val APP_NAME = "pynapli-server"

        private val terminalErrorCodes =
            setOf(
                "INVALID_ARGUMENT",
                "UNREGISTERED",
                "SENDER_ID_MISMATCH",
                "THIRD_PARTY_AUTH_ERROR",
            )

        fun fromConfig(config: ServerConfig): FirebaseAdminPushNotificationSender {
            val credentials = resolveFirebaseCredentials(config)
            val options =
                FirebaseOptions
                    .builder()
                    .setCredentials(credentials)
                    .apply { config.firebaseProjectId?.let(::setProjectId) }
                    .build()

            val app =
                FirebaseApp.getApps().firstOrNull { it.name == APP_NAME }
                    ?: FirebaseApp.initializeApp(options, APP_NAME)
            return FirebaseAdminPushNotificationSender(app)
        }
    }
}

/**
 * Which credential source the Firebase Admin SDK should use, in precedence order. An explicit
 * service-account (inline JSON or a file path) wins; otherwise the server falls back to Application
 * Default Credentials — the keyless path that picks up `gcloud auth application-default login`
 * locally and the attached service account on Cloud Run. Kept pure so the precedence is unit-testable.
 */
internal enum class FirebaseCredentialSource { INLINE_JSON, FILE_PATH, APPLICATION_DEFAULT }

internal fun firebaseCredentialSource(config: ServerConfig): FirebaseCredentialSource =
    when {
        config.firebaseServiceAccountJson != null -> FirebaseCredentialSource.INLINE_JSON
        config.firebaseServiceAccountPath != null -> FirebaseCredentialSource.FILE_PATH
        else -> FirebaseCredentialSource.APPLICATION_DEFAULT
    }

internal fun resolveFirebaseCredentials(
    config: ServerConfig,
    applicationDefault: () -> GoogleCredentials = { GoogleCredentials.getApplicationDefault() },
): GoogleCredentials =
    when (firebaseCredentialSource(config)) {
        FirebaseCredentialSource.INLINE_JSON ->
            ByteArrayInputStream(config.firebaseServiceAccountJson!!.toByteArray(StandardCharsets.UTF_8))
                .use(GoogleCredentials::fromStream)
        FirebaseCredentialSource.FILE_PATH ->
            FileInputStream(config.firebaseServiceAccountPath!!).use(GoogleCredentials::fromStream)
        FirebaseCredentialSource.APPLICATION_DEFAULT -> applicationDefault()
    }

/**
 * Platform-agnostic push-delivery decisions for a notification kind, resolved by [forKind] so the
 * rules are unit-testable without constructing Firebase objects (whose builders are write-only). The
 * Firebase APNs/Android configs are a thin translation of these values.
 *
 *  - [highUrgency]: high-urgency kinds get immediate/heads-up delivery; others are power-considerate.
 *  - [apnsPriority]: APNs `apns-priority` header (10 immediate, 5 throttled).
 *  - [collapseKey]: the APNs collapse id (capped at 64 bytes), per kind so a burst of the same kind coalesces. MC-5
 *    (M21): a message's is `message:<conversationId>`, so pushes from two chats no longer replace each other on iOS
 *    (the collapse id is also the delivered notification's identifier, so one chat keeps one entry).
 *  - [androidCollapseKey]: the FCM collapse key, or null for a non-collapsible push. FCM keeps at most four
 *    collapse keys per device (official docs), so a key per chat would crowd out the other kinds: a message is
 *    non-collapsible on Android instead, and the app posts it under a per-chat tray tag (M22).
 *  - [androidTtlMillis]: the FCM Android time to live, or null for FCM's default (4 weeks). MC-5: a message's is
 *    [MESSAGE_ANDROID_TTL_MILLIS]. FCM stores at most 100 non-collapsible messages for an offline device and drops them
 *    all past that, so stale message pushes expire before they pile up (the app shows one "New messages" entry when
 *    FCM still drops some: PynapliFirebaseMessagingService.onDeletedMessages).
 */
internal data class PushDeliveryConfig(
    val highUrgency: Boolean,
    val collapseKey: String,
    val androidCollapseKey: String? = collapseKey,
    val androidTtlMillis: Long? = null,
) {
    val apnsPriority: String get() = if (highUrgency) "10" else "5"

    companion object {
        private val highUrgencyKinds =
            setOf(
                NotificationKind.SYSTEM_SAFETY,
                NotificationKind.SAFETY_CHECK_IN_DUE,
                NotificationKind.SAFETY_OVERDUE_SELF,
                NotificationKind.SAFETY_PARTNER_OVERDUE,
                NotificationKind.MESSAGE,
                NotificationKind.MATCH,
                NotificationKind.PARTNER_CHAT_INVITE,
                NotificationKind.TONIGHT_INVITE,
                NotificationKind.PSYNC_INVITE,
            )

        /** [subjectId]: the notification row's subject; for a [NotificationKind.MESSAGE] it is the conversation. */
        fun forKind(
            kind: String,
            subjectId: UUID? = null,
        ): PushDeliveryConfig {
            val kindKey = kind.ifBlank { "notification" }.take(APNS_COLLAPSE_ID_MAX)
            val ttl = if (kind == NotificationKind.MESSAGE) MESSAGE_ANDROID_TTL_MILLIS else null
            if (kind == NotificationKind.MESSAGE && subjectId != null) {
                return PushDeliveryConfig(
                    highUrgency = kind in highUrgencyKinds,
                    collapseKey = "${NotificationKind.MESSAGE}:$subjectId".take(APNS_COLLAPSE_ID_MAX),
                    androidCollapseKey = null,
                    androidTtlMillis = ttl,
                )
            }
            return PushDeliveryConfig(highUrgency = kind in highUrgencyKinds, collapseKey = kindKey, androidTtlMillis = ttl)
        }

        /** MC-5: a message push older than this is stale (the inbox has it), so FCM drops it rather than store it. */
        const val MESSAGE_ANDROID_TTL_MILLIS: Long = 4 * 60 * 60 * 1_000L

        private const val APNS_COLLAPSE_ID_MAX = 64
    }
}

/**
 * APNs delivery config for an FCM message. FCM is the APNs transport, so iOS rendering (sound, badge,
 * lock-screen behaviour, notification-service-extension support) is controlled here rather than in
 * Swift. `mutable-content=1` lets a future iOS notification-service extension localise/redact the
 * payload; the data payload travels in the FCM message alongside `aps`. AC-6 (A4): the message has no
 * top-level `notification` block any more, so the title and body travel only in `aps.alert` here.
 */
internal fun apnsConfigFor(
    kind: String,
    title: String,
    body: String,
    subjectId: UUID? = null,
): ApnsConfig {
    val delivery = PushDeliveryConfig.forKind(kind, subjectId)
    val aps =
        Aps
            .builder()
            .setAlert(
                ApsAlert
                    .builder()
                    .setTitle(title)
                    .setBody(body)
                    .build(),
            ).setSound("default")
            .setMutableContent(true)
            .setCategory(kind)
            .build()
    return ApnsConfig
        .builder()
        .setAps(aps)
        .putHeader("apns-priority", delivery.apnsPriority)
        .putHeader("apns-push-type", "alert")
        .putHeader("apns-collapse-id", delivery.collapseKey)
        .build()
}

/**
 * Android delivery config. AC-6 (A4): Android pushes are data-only, so every kind is sent HIGH. A
 * NORMAL data message can wait out Doze; HIGH lets FCM wake the device and run
 * PynapliFirebaseMessagingService promptly when the app is backgrounded or killed. How loud the
 * notification is stays a client decision (channel importance), so [PushDeliveryConfig.highUrgency]
 * now drives APNs only. No `data` here: `android.data` replaces the top-level data rather than merging
 * with it (FCM v1), which would drop `kind` and `payload`.
 */
internal fun androidConfigFor(
    kind: String,
    subjectId: UUID? = null,
): AndroidConfig {
    val delivery = PushDeliveryConfig.forKind(kind, subjectId)
    val builder = AndroidConfig.builder().setPriority(AndroidConfig.Priority.HIGH)
    delivery.androidCollapseKey?.let(builder::setCollapseKey)
    // AndroidConfig.Builder.setTtl takes milliseconds.
    delivery.androidTtlMillis?.let(builder::setTtl)
    return builder.build()
}

/**
 * The FCM message for one device. AC-6 (A4): no top-level `notification` block on any platform. With
 * one, the FCM SDK draws an Android push itself whenever the app isn't in front, so onMessageReceived
 * never runs: no deep-link target, no channel, and the real app icon and name even under the discreet
 * launcher alias. Android gets a data-only message carrying the copy as `title`/`body` data keys, and
 * the service draws it; iOS gets the copy in the APNs alert. Internal for tests (FcmMessageBuilderTest).
 */
internal fun fcmMessageFor(
    target: PushDeliveryTarget,
    notification: NotificationDeliveryRecord,
): Message =
    Message
        .builder()
        .setToken(target.deviceToken)
        .putAllData(notification.toPlatformDataPayload(target))
        .setAndroidConfig(androidConfigFor(notification.kind, notification.subjectId))
        .setApnsConfig(apnsConfigFor(notification.kind, notification.title, notification.body, notification.subjectId))
        .build()

/**
 * [toDataPayload] plus, for an Android device, the copy the service draws (`title`, `body`). iOS shows
 * the APNs alert, so its data map stays routing-only. The copy is the privacy-safe text the outbox row
 * already holds (detail level and the anonymous-kind wording are applied when the row is written).
 */
internal fun NotificationDeliveryRecord.toPlatformDataPayload(target: PushDeliveryTarget): Map<String, String> {
    val routing = toDataPayload(target)
    if (target.platform != ANDROID_PUSH_PLATFORM) return routing
    return routing + mapOf("title" to title, "body" to body)
}

private const val ANDROID_PUSH_PLATFORM = "android"

/**
 * The FCM data map for a push. S2-6a / AC-1: a like's, flirt's or view's sender is a paid reveal, so for
 * [NotificationKind.ANONYMOUS_ACTOR_KINDS] it never rides on the push: no `actorUserId` and no `subjectId`
 * (dropped here as well, so a row queued before the drafts stopped setting a subject can't carry the
 * actor). Its `payload` is rebuilt from [ANONYMOUS_PAYLOAD_KEYS] alone, so a row queued before AC-1 with
 * `actorUserId`, `viewerUserId` or `requesterUserId` in its stored JSON sends none of them. Internal for
 * tests (FirebasePushDataPayloadTest).
 */
internal fun NotificationDeliveryRecord.toDataPayload(target: PushDeliveryTarget): Map<String, String> =
    buildMap {
        val anonymous = kind in NotificationKind.ANONYMOUS_ACTOR_KINDS
        put("notificationId", notificationId.toString())
        put("recipientUserId", recipientUserId.toString())
        put("kind", kind)
        put("platform", target.platform)
        put("createdAt", createdAt.toString())
        subjectId?.takeUnless { anonymous }?.let { put("subjectId", it.toString()) }
        actorUserId?.takeUnless { anonymous }?.let { put("actorUserId", it.toString()) }
        put("payload", if (anonymous) anonymousPayload(payloadJson) else payloadJson)
    }

/** The only payload keys an anonymous-actor push sends (AC-1): routing, never who. */
private val ANONYMOUS_PAYLOAD_KEYS = setOf("kind", "detailLevel", "target", "activityTab", "activityEventType")

/** [payloadJson] cut down to [ANONYMOUS_PAYLOAD_KEYS]; JSON that doesn't parse as an object sends `{}` (fails closed). */
private fun anonymousPayload(payloadJson: String): String {
    val stored = runCatching { Json.parseToJsonElement(payloadJson).jsonObject }.getOrNull() ?: return "{}"
    return JsonObject(stored.filterKeys { it in ANONYMOUS_PAYLOAD_KEYS }).toString()
}
