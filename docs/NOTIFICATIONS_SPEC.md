# Pynapli Notifications Spec

Last updated: 2026-05-06

## Purpose

Notifications bring users back into Pynapli without exposing sensitive lifestyle context.

Core rule:

> Ktor decides notification eligibility and copy. Firebase Cloud Messaging delivers it.

## Notification Categories

- Messages
- Matches
- Activity
- Flirts
- Partner links
- Partner chat invites
- Psync
- Playing Tonight
- Private albums
- Subscriptions
- Safety/moderation
- System/account

## Privacy Detail Levels

Users can choose:

- Private: generic only.
- Standard: names for messages/matches.
- Detailed: names and activity types.

Default:

- Private or Standard, depending platform onboarding choice.

Avoid explicit lifestyle terms in push notifications by default.

## Copy Rules

Good:

- You have new Activity.
- Someone viewed your profile.
- You have a new match.
- Alex sent a message.
- Jamie invited you to a chat.
- Your session ends in 15 minutes.

Avoid:

- A hot couple wants you.
- Someone wants to swap.
- Your private album got attention.
- Lifestyle action nearby.

## Actionable Notifications

Action buttons can be useful for:

- Partner link request: Accept / Deny.
- Partner chat invite: Accept / Deny.
- Psync invite: Accept / Deny.
- Playing Tonight approval: Approve / Decline.

Rules:

- Background action sends result to Ktor.
- Ktor validates current state.
- If stale, app shows neutral stale-state copy.

## Do Not Disturb

Respect:

- iOS Focus.
- Android Do Not Disturb.
- User-defined quiet hours.

During quiet hours:

- Safety/moderation/account-critical notifications can still be queued or delivered according to severity.
- Social notifications should be queued and grouped.

MVP behavior:

- Users can enable quiet hours from app settings and choose a preset overnight window.
- Android saves the user's local timezone with the preference.
- Ktor validates the saved window and timezone.
- The dispatch worker defers non-safety notifications until quiet hours end by returning the outbox row to `pending` with a future `available_at`.
- `system_safety` notifications bypass quiet hours. They are sent for photo verification decisions
  (approved, rejected, revoked) and when an admin rejects a held profile photo, with the generic
  "Pynapli safety" copy; the payload carries only an `event` name, never the reason or a media URL.

## Grouping

Group noisy social signals:

- Views.
- Flirts.
- Likes.

MVP server grouping:

- Message notifications are throttled per recipient/conversation thread for 90 seconds.
- Profile view notifications are throttled per recipient for 6 hours.
- Flirt notifications are throttled per recipient/actor pair for 6 hours.
- Private album request notifications are throttled per recipient/actor pair for 6 hours.
- Like notifications (`like`, S2-6a): at most one per recipient per 4 hours, whoever liked. Likes after
  the first in a window send nothing (no count, no follow-up push); Likes You shows them all.
- Pineapple Like notifications (`pineapple_like`, S2-6a) are throttled per recipient/actor pair for 6 hours.
- Action-required notifications are not grouped in this pass because they should remain individually visible.

### Like pushes (S2-6a, 2026-12-04; suites green, emulator QA passed)

- Kinds: `like` ("New like" / "Someone liked you.") and `pineapple_like` ("New Pineapple Like" /
  "Someone sent you a Pineapple Like."). Discreet detail level shows the generic "Pynapli / You have a
  new update." as for every kind. No names, no lifestyle terms.
- Sent for every like the recipient receives: a Swipe like or Pineapple Like, and a like delivered from
  a Psync session. Enqueued from the like's match side effect (SWIPE_IMPLEMENTATION_SPEC "Match side
  effects") after commit, only when the Likes You row's gate passed (no block, unmatch or risk hold).
  Never for a like the recipient's "Who can like me" refused (those are never recorded), never for a
  like that made a match (the `match` push covers it, like-backs included). Re-checked when the side
  effect is delivered and again when the push is about to be sent (`NotificationDispatchLiveness`, S2-6a
  review: a push held for quiet hours or a retry can outlive its like): the like still live (not rewound
  or retired), no match, never unmatched, no block either way, and both the recipient and the liker
  active, undeleted and outside the quarantine / terminate risk tiers, with the liker's profile visible
  (the Likes You feed's filters). A push that no longer holds is skipped (`NO_LONGER_LIVE`), not sent.
- Preferences: the Activity and Flirts switches (likes land in Activity's Flirts tab). No new setting.
- Payload: routing only (`target = activity`, `activityTab = flirts`, `activityEventType`). Who liked is a
  paid Likes You reveal, so neither the payload nor the subject carries the liker, and the FCM data
  drops `actorUserId` for these kinds (`NotificationKind.ANONYMOUS_ACTOR_KINDS`); the server keeps the
  actor only for gates and the Pineapple Like pair throttle.
- Throttled kinds use the throttle bucket as their idempotency key, so a redelivered side effect never
  queues a second push.

Keep action-required notifications individual:

- Partner invite.
- Psync invite.
- Playing Tonight approval.
- Safety/moderation.

## FCM Payload Rules

Payload should include:

- Notification type.
- Deep link.
- Privacy-safe title/body.
- Actor ID where allowed.
- Thread/session ID where allowed.
- Collapse/group key.

Do not include:

- Message contents if user disabled previews.
- Explicit lifestyle tags.
- Exact location.
- Private album URLs.
- Sensitive verification data.

## Server Delivery Path

Ktor owns notification eligibility, copy, and queueing. Product actions enqueue rows in `notification_outbox`; the dispatch worker claims pending rows, sends to active push devices, and marks each row `sent`, `skipped`, `pending` for retry, or `failed`.

A push device follows the session that registered it (`push_devices.session_id`, V86). A device counts as active only while that session is unrevoked and unexpired, so a remote sign-out, password reset, ban or account deletion silences the phone even though the app never unregistered. Devices registered before V86 have no session and stay active until the app re-registers on its next start; account deletion disables every device outright.

Before each claim cycle, the dispatch worker recovers stale `processing` rows that have not been updated for 10 minutes. Recovered rows return to `pending` with `last_error = STALE_PROCESSING_RECOVERED`, which prevents a crash or forced stop from permanently stranding notifications.

Local development uses `PYNAPLI_NOTIFICATION_PUSH_PROVIDER=local`, which exercises the full dispatcher without contacting Firebase. Production/staging can switch to `PYNAPLI_NOTIFICATION_PUSH_PROVIDER=firebase` when `PYNAPLI_FIREBASE_SERVICE_ACCOUNT_PATH` or `PYNAPLI_FIREBASE_SERVICE_ACCOUNT_JSON` is configured.

The Firebase sender uses privacy-safe title/body plus a data payload containing IDs and routing metadata only. Message bodies, private media URLs, exact location, and explicit lifestyle language stay out of push payloads. The default notification detail level is discreet copy.

### Android data-only delivery (AC-6, 2026-12-10; built, gates and device QA not yet run)

- **No `notification` block (A4).** With one, the FCM SDK draws the push itself whenever the app isn't in front, and `onMessageReceived` never runs. The tap then had no deep-link target, the push skipped the channel, and the shade showed the launcher icon even under the discreet alias. Android messages are now data-only with `title`/`body` data keys and `android.priority = high` for every kind (Firebase: a high-priority message may wake a dozing device; normal can wait out Doze). iOS carries the copy in the APNs alert. Shape: API_CONTRACT_SPEC "Push message shape per platform"; tests: `FcmMessageBuilderTest`.
- **One drawer.** `PynapliFirebaseMessagingService` draws every Android push in the foreground, background or killed state. It sets the `pynapli_social` channel, the copy (data keys, then a legacy notification block, then per-kind fallback copy that never names the app) and the deep-link Intent, and adds the "I'm OK" action on the member's own check-in reminders, which a killed app now gets too.
- **Discreet launcher alias.** When `DiscreetLauncherAlias` is enabled (read from PackageManager, so it holds in a cold process), the small icon is the calculator glyph (`ic_notification_discreet`) and the title is the alias label ("Calculator"). The body never comes from the push: it is "New update", and each safety kind gets a fixed neutral line instead (`PushNotificationRules.discreetSafetyBody`, e.g. "Check-in reminder. Tap to confirm you're OK."), which never names the app or dating. Server copy is not trusted for this; the server's safety bodies also never name the app (`NotificationSafetyCopyTest`). **Known limit (founder call):** Android draws the app name in the shade header from the application label ("Pynapli"). An app can't change it per notification; `android.substName` needs a privileged permission. The only full fix is a neutral application label for everyone.
- **Foreground (A24).** While MainActivity is started, kinds with an in-app banner are not drawn: message, like, pineapple_like, flirt, album_request, album_granted, partner_chat_invite and psync_invite (the Activity badge types), and tonight_invite only when its payload carries `requestsRow: "true"` (AC-6: the server sets it only when the partner's Requests row, and so the banner, was written; that write is best effort, so without the flag the push draws). Kinds with no banner still post: match and profile_view (not badge types), safety, system_safety, the other Tonight kinds, Psync session, partner links and unknown kinds (`PushNotificationRules`, `PushNotificationRulesTest`). **Resume grace:** for 30 s after `onStart` the banner kinds still post. The resume reconnect never banners in that window (`ActivityStateHolder.RESUME_QUIET_WINDOW`), so without the grace a push landing just after a resume would get neither. `PushNotificationRules.FOREGROUND_GRACE_MILLIS` is defined as that same constant, so the two windows move together; `AppForegroundSignal` holds the `elapsedRealtime` of the last `onStart` (null while stopped). Firebase may demote an app instance whose high-priority messages repeatedly show nothing, judged over 7 days. Foreground skips are a small share, but watch delivery latency once FCM is live.
- **Who may deep-link (security).** `MainActivity` is `exported="false"`; only the launcher aliases are exported, and any installed app can start them with any extras. Every PendingIntent the app builds (the notification content intent and the "I'm OK" action, both in `PynapliNotificationDeepLinks`) addresses `MainActivity` by class, and an alias launch keeps the alias's ComponentName. So the `pynapli.deep_link.*` extras are honoured only when `intent.component` is `MainActivity` (`deepLinkForLaunch`, used by both `onCreate` and `onNewIntent`). On an alias launch they are ignored, whoever set them. This blocks another app from triggering a silent "I'm OK" check-in or opening a chosen profile or conversation.
- **Fallback deep link (navigation only).** A notification the system still draws from an older server's message launches through the launcher alias with the raw FCM data as extras. `MainActivity` reads only the `kind` extra and maps it through `targetForKind`/`activityTabForKind`, so it still lands on the right tab. A raw `target`, `payload`, event, conversation or actor id is ignored: the fallback never opens a specific profile, conversation or row, and never maps to `safety_ok` or any other action (a safety kind only opens the safety sheet). A plain launcher start (no `kind`) is untouched. Tests: `PushNotificationRulesTest` (raw-extras rules).
- **"I'm OK" clears the reminder.** An action tap never auto-cancels, so the member's own check-in reminders (due, overdue) are posted under the tag `pynapli.safety_self`, and the "I'm OK" intent carries the notification id. When a check-in succeeds (`SafetyCheckInStateHolder.checkedIn`, from the action or in-app), `MainActivity` cancels that notification and every other one under the tag. A failed check-in leaves them in the shade.
- **Older-server notification blocks.** The manifest sets `default_notification_icon` (the bell) and `default_notification_channel_id` (`pynapli_social`, created in `PynapliApplication`) for such pushes.

#### Android push QA

`scripts/android-activity-qa.ps1` replays the fallback tap without FCM: `am start` with only `--es kind album_request` must open Activity > Requests. The data-only path needs a build with the founder's `google-services.json`, the server on `PYNAPLI_NOTIFICATION_PUSH_PROVIDER=firebase` and a registered device. Run it by hand:

1. **Backgrounded:** press Home, then trigger a flirt to the device's member from a second account. Expect a notification with the bell icon, the `pynapli_social` channel (long-press, then Settings) and the server's copy. Tapping it opens Activity > Flirts.
2. **Killed:** swipe the app away (not Force stop, which blocks FCM by design), then trigger a message. Expect the notification to arrive promptly. Tapping it opens Messages on that conversation.
3. **Discreet alias:** switch on Discreet app icon, background the app and trigger a like. Expect the calculator small icon, the title "Calculator" and the body "New update". The header still reads "Pynapli" (known limit above).
4. **Foreground:** with the app open on the Grid for over 30 s, trigger a flirt. Expect the in-app banner and no tray entry. Then trigger a safety check-in reminder (short timer) and expect a tray entry with "I'm OK".
5. **Killed + safety:** with the app swiped away, let a check-in come due. Expect the "I'm OK" action on the notification. Tap it: the app checks in and the reminder leaves the shade.
6. **Foreign deep link refused:** `adb shell am start -n com.pynapli.app/.DefaultLauncherAlias --es pynapli.deep_link.target safety_ok` (with a night shared) must not check in, and `--es kind album_granted --es ownerUserId <id>` must open Activity > Requests, not that profile.
7. **Discreet + safety:** under the discreet alias, let a check-in come due. Expect "Calculator" and "Check-in reminder. Tap to confirm you're OK.".
6. **iOS (needs a Mac):** each kind shows the APNs alert title/body, and anonymous kinds carry no actor. Not yet run.

## Android Channels

Built: one channel, `pynapli_social` ("Activity and messages", default importance), created at app start and before each push is drawn. The split below is still only a recommendation. AC-6 added no channel.

Recommended channels:

- `messages`
- `matches_activity`
- `partner_actions`
- `system_safety`
- `silent_updates`

## In-App Bell

The bell is for action-required or account/system items, not a duplicate Activity feed.

Bell includes:

- Partner link requests.
- Partner chat invites.
- Psync invites.
- Playing Tonight approvals.
- Subscription/account notices.
- Moderation/safety notices.

Activity includes:

- Views.
- Likes.
- Flirts.
- Matches.
- Album requests.

Messages includes:

- Chat threads.

MVP implementation:

- Profile hub shows a bell/action center badge for pending action items.
- Profile link invites use the profile-link accept/decline Ktor endpoints.
- Partner chat invites use the conversation partner-invite accept/decline Ktor endpoints.
- The bell composes pending action state from source-of-truth APIs; Activity remains the social-history feed.
- In-app Activity banners route to the matching Activity tab when tapped.
- OS push notifications carry safe app deep-link payloads. Message notifications open Messages/conversation context, and Activity notifications open the relevant Activity tab (no event id and no row focus; pruned in AC-7, A25).

## Rate Limits

Server-side notification limits:

- [x] Message notifications grouped per thread.
- [x] Flirt notifications capped per sender/recipient window.
- [x] View notifications aggregated.
- [x] Private album request notifications capped per requester/recipient window.
- [ ] Like notifications at most one per recipient per 4 h and Pineapple Like notifications capped per
  sender/recipient window (6 h) (S2-6a; suites green, emulator QA passed).

## Implementation Checklist

- [ ] SEC-7 (2026-12-12, written, not yet run): a push device ends with its session. V189 makes
  `push_devices.session_id` `ON DELETE CASCADE`, and a trigger disables the device when its session is
  revoked (logout, sign out other devices, password reset, reuse detection, deletion). NULL-session rows
  are disabled, and delivery and the active-device count require a live session. Sign-in re-binds through
  the registration fingerprint. Android forgets its stored registration on a real sign-out (not during
  the cold-start session check), so signing back in always re-registers, and it draws no push while no
  registration is stored. `PushDeviceSessionIntegrationTest`.

- [x] FCM token management exists.
- [x] Ktor notification service exists.
- [x] Notification detail settings exist.
- [x] Server notification outbox exists.
- [x] Local-dev dispatch worker exists.
- [x] Firebase Admin sender is provider-gated by server config.
- [x] Quiet hours exist.
- [x] Actionable notifications validate through Ktor.
- [x] Bell is not a duplicate Activity feed.
- [x] Push copy avoids explicit terms by default.
- [x] Noisy social notifications have server-side throttle keys.
- [x] Stale processing notification rows are recovered.
- [x] In-app Activity notification banners route to the relevant Activity tab.
- [x] OS notification deep links open the relevant Activity tab/row fallback path.
- [ ] Android pushes are data-only and drawn by the app in every app state, with the discreet alias icon and title, no OS notification on top of the in-app banner, and a raw-extras deep-link fallback (AC-6; built 2026-12-10, gates, FCM device QA and iOS Mac QA not yet run).
- [x] Every notification kind can be stored. (V84 brings the `notification_outbox` kind check in line with `NOTIFICATION_KINDS`; it had drifted since V24, so for any user with a registered device the Playing Tonight, Psync and album-grant pushes violated it and failed the request that sent them. `NotificationOutboxKindsIntegrationTest` inserts one row per kind against the real schema so the two can't drift again, and an outbox write failure is now logged and dropped rather than failing the action that triggered it.)

## Do Not Implement

- Do not send explicit lifestyle terms by default.
- Do not include private media URLs in payloads.
- Do not bypass OS Do Not Disturb.
- Do not send fake notifications.
- Do not let Firebase decide product eligibility.
