# Pynapli Onboarding And Auth Spec

Last updated: 2026-11-26

## Purpose

Onboarding should collect the minimum information needed to make the first grid useful, then defer deeper profile completion.

Core rule:

> Get users safely to a useful grid fast. Deep detail comes later.

## Auth Methods

Launch:

- Email/password.
- Apple Sign In (server built behind a flag; see "Social Sign-in").
- Google Sign In (same).

Optional later:

- Phone verification.

Session security:

- Secure token storage: iOS Keychain / Android Keystore.
- Refresh-token rotation.
- Remote logout per device.
- Active sessions list in settings.

## Membership Privacy (no account oracles)

Someone who knows a member must not be able to confirm the member has an account. Unauthenticated
auth endpoints that take an email therefore answer, and do the same work, whether or not the
address is a member (server rules, enforced 2026-11-19):

- **Sign-in** (`/v1/auth/email/login`, and `/v1/auth/account-appeal` which shares
  `AuthService.verifyCredentials`): the password is always checked once with PBKDF2 at the current
  parameters; an unknown address is checked against `PasswordHasher.decoyHash` (random bytes at the
  current iteration count). Unknown address, wrong password, and a suspended/banned/paused account
  with a wrong password all return the same `401 INVALID_CREDENTIALS`, and spend the same failed
  sign-in budgets. Account status (`ACCOUNT_NOT_ACTIVE`, `ACCOUNT_NOT_RESTRICTED`) is revealed only
  after the right password. Deleted accounts never match (treated as unknown).
- **Password reset request** (`/v1/auth/password/reset-request`): answers `200 {"sent":true,
  "resetRequestId":"…"}` after only the provider check, the rate limit and the email-format check, none
  of which depend on membership. `resetRequestId` (SEC-1 review) is an opaque 128-bit random handle,
  issued to members and strangers alike; the server stores only its hash, on the code row that request
  wrote. Codes are 8 digits (SecureRandom). A new request no longer retires earlier codes; a finished
  reset consumes every live code of the account. Per-address issuance caps (10 an hour, 30 a day, on
  the normalised address) are soft: past them the answer is the same 2xx, with a handle, and no email. The account lookup, the code write and the email run off the request path on the
  server's background scope (`launchResetWork`; the handler never waits for them); a failure there is logged by exception type only
  (never the address or code) and cannot change the answer. Non-active accounts get no email, like
  unknown addresses.
- **Password reset completion** (`/v1/auth/password/reset`): needs the `resetRequestId` of the
  request that sent the code, plus the address and the code. An unknown address, an unknown or missing
  handle, a dead code and a wrong code all do the same reads and the same attempt write (a zero-row
  update when there is no live code) and answer `INVALID_RESET_CODE`. Every check spends one of that
  handle's 5 attempts in one atomic `UPDATE … RETURNING` *before* comparing, so parallel guesses get
  distinct attempt numbers and never more than 5 compares. Attempts count per handle: guesses against
  someone else's handle, or with none, never spend the owner's code. The account always comes from the
  code's row and must match the typed address.
- Rate limits for these flows key on the typed address (and client IP / device), never on whether
  it is a member.

Known residuals:

- **Sign-up** (`/v1/auth/email/signup`, `/verify`, `/resend`): closed 2026-11-19 by verifying the
  address first; see "Email Sign-up (Membership Privacy)" below for its rules and residuals.
- Tiny timing differences remain (an index hit versus miss; a one-row versus zero-row update on a
  wrong reset code). If the PBKDF2 iteration count is ever raised, accounts still on the old count
  verify faster than the decoy: rehash on successful sign-in when that happens.
- Reset budgets (SEC-1, 2026-12-10; review round the same day): the hourly budgets
  (`AUTH_PASSWORD_RESET` 5/h, `AUTH_PASSWORD_RESET_VERIFY` 15/h) key on the normalised address **plus the
  client network** (an IPv6 client counts as its /64), so a stranger filling their own budget doesn't
  lock the owner out, and `/password/reset` also has a per-network request ceiling
  (`AUTH_PASSWORD_RESET_VERIFY_IP` 30/h). There is no per-address refusal on checks any more: a code is
  only reachable through its own handle, which only the inbox owner's request returns, so guesses
  without it cost the owner nothing. Issuance is capped per address (`AUTH_PASSWORD_RESET_ISSUE_HOURLY`
  10/h, `AUTH_PASSWORD_RESET_ISSUE_DAILY` 30/day), silently.
- Accepted residual (founder decision, review round): an attacker spread over many networks can use up
  an address's issuance caps, which delays the owner's reset by up to an hour at a time (a day at
  most) but can never take the account over: each emailed code still needs its own handle and is
  limited to 5 attempts at an 8-digit code. Support can help a member who is kept out.

## Signup Flow

Shipped ordering (founder Grindr-reference capture 2026-06-10, refining the
2026-06-09 DOB-first decision — an underage visitor is stopped before any account
data is collected):

0. Welcome landing (2026-11-24): the value line, **Create account** (primary, opens this
   stepper) and **Sign in** (secondary, opens the sign-in form), with Continue with Google /
   Apple above them when switched on (see "Continue with Google / Apple: client"). The screen
   takes no email. There is no other
   create-account form: sign-out and leaving the stepper land on sign-in mode.
1. Date of birth: on phones (compact width) a day / month / year scroll wheel that starts on a
   neutral date (1 January, 25 years back, never "exactly 18 years ago"); the start is not an
   answer, so Next stays off until a wheel moves. Wider windows (web, desktop, tablet) keep typed
   DD/MM/YYYY numeric fields (DD/MM/YYYY ordering founder-confirmed for the future Europe
   launch), and the wheel offers "Type your birthday instead" (also the screen-reader-friendly
   path; each wheel is one adjustable semantics node). Both write the same fields, so validation
   is calendar-strict either way; underage stop screen on failure. The age check stays
   server-side (`validateSignupAgeGate`). The stop is sticky (founder decision 2026-11-24): the
   typed birthday is dropped, back and "Go back" leave for the welcome landing instead of
   reopening the birthday, and for 24 hours Create account goes straight back to the stop
   (`UnderageStopStore`: only the stop's time, in app storage on phones and `sessionStorage` on
   the web, memory in the dev desktop shell). Sign in stays available; the copy is unchanged.
2. Policies: dedicated "Review our policies" step — Terms of Service and Privacy
   Policy rows each with a Read link to the canonical URLs (an Android Custom Tab over the app, a
   new browser tab on the web; iOS still opens Safari), one Accept button recording both
   acceptances.
3. Create account with email/password (10+ characters, not on the common-password list). This
   only *starts* the sign-up: nothing is created and no session exists yet (see Email Sign-up).
4. "Check your email": the 6-digit code from the email; it submits itself at the sixth digit. The
   account and the session are created only when it checks out. "Send a new code" (after a 30 s
   countdown, the same for every address), "Use a different email" and "Already have an account?
   Sign in" are always there.
5. Location permission, after value is explained; required (LOC-1, founder 2026-12-08: no "Skip for
   now", as on Tinder and Grindr). The step moves on only once a location reached the server.
6. "Your profile": one consolidated step. Gender is required (S2-4c, founder decision 2026-12-03):
   five chips (Man, Woman, Trans Man, Trans Woman, Non-Binary), no self-describe, and Done stays
   off until one is picked; it is saved with the display name in one profile update (labelled
   `genderSource = onboarding` for the server's gender history; setting it is free and does not use
   the one in-app change). Photo (previewed once chosen, honest nudge copy) and display name
   (15-char cap) stay optional; its button reads Done. A resume prefills a gender already saved.
   After the code (or the Google / Apple sign-up) the step reads `/me`: an account that starts with a
   gender preset by the server (deletion fingerprint, `genderChangeAvailable: false`) shows it picked
   and read-only with the standard locked copy ("Contact support to change your gender."), never
   saying why (an address can be recycled or shared), and Done saves that gender; a `GENDER_CHANGE_LOCKED` answer at Done (when /me was
   late) adopts the server's gender and saves again.
7. First grid.

Back (Android system back, Esc on desktop, browser back on the web, where every step has its own
`/signup/...` history entry): one step back; from the birthday to the welcome landing; from the
code step to email and password (dropping the started sign-up). After the code the account exists,
so back is consumed on Location and Profile and never leaves the app mid-sign-up. The URL never
moves the stepper forward: a `/signup/...` link always starts at the birthday.

Keyboard and autofill: every field declares its autofill content type (email, new or current
password, one-time code, birth date parts), Next/Done move through the fields, Enter on a
hardware keyboard does the same, and each step's first field takes focus.

Orientation, lifestyle tags, and looking-for are deferred entirely to profile edit — the stepper
collects only what the first grid needs (gender is the one profile field it requires, since
filters, Swipe and Playing Tonight read member kinds from it).

Existing members without a gender (signed up before S2-4c, or self-described before V150 cleared
it) get a full-screen "Pick your gender" screen (`GenderGateScreen`, decided by
`GenderGateStateHolder` from their own `/me` with `ProfileTaxonomies.needsGender`). It is the same
composable on Android, iOS, web and desktop (App.kt), shown after sign-in and never while the
sign-up stepper runs; it has no close, no Esc and no back of its own, and lifts once a gender is
saved (`genderSource = gate`). It fails open: the check runs alongside the main app (holding every
cold start on `/me` would undo the instant cached Grid), a failed `/me` shows nothing and the next
start asks again, so a legacy member may see the Grid for a moment before it takes the screen. Notifications
permission is requested after the first grid (see Permissions), never inside the stepper.

## Continue with Google / Apple: client

Section 5 of the onboarding + first grid plan. The server half (verifier, routes, migration,
error codes) is specified by the server's own subsection; this one is what the apps do.

**When the buttons show.** Off by default. A button shows only when the server's
`GET /v1/auth/social/config` says that provider is on **and** the platform can run it
(`SocialSignInProvider.supports`, which includes "this build or page carries the client id"). A
failed or missing config, or `404 SOCIAL_SIGN_IN_UNAVAILABLE` from any call, hides them all. A
platform with no provider never asks the server. Where:

| Platform | Google | Apple |
|---|---|---|
| Android | Credential Manager, button flow (`GetSignInWithGoogleOption`) | hidden (a web flow inside the app is out of scope) |
| Web | Google Identity Services, popup | Sign in with Apple JS, popup |

On every platform a provider's button also waits for its official logo file: no file in, no button
(`GOOGLE_MARK_IS_OFFICIAL_ARTWORK` / `APPLE_MARK_IS_OFFICIAL_ARTWORK`, both shipped false; DESIGN_SPEC
"Sign-in provider buttons").
| iOS | hidden until the Xcode project (D1) | hidden until D1 (`ASAuthorizationController`) |
| Desktop (dev) | hidden | hidden |

The welcome landing shows them above Create account, followed by an "or" rule; the sign-in form
offers them under its Sign in button. The app never signs anyone in on its own: there is no One
Tap or automatic sign-in prompt, only the button.

**One attempt.** Tap -> `POST /v1/auth/social/nonce` (a fresh single-use nonce, every attempt) ->
the provider's own UI with that nonce -> `POST /v1/auth/social/{google|apple}` with the ID token,
the nonce, Apple's authorization code, and the same device/platform/app-version fields as an
email login. A known identity gets the same session as an email login. The nonce handed to the
provider is decided in one place, `SocialProviderNonce` (API_CONTRACT_SPEC "Section 5 contract"):
Google gets the raw server nonce, Apple (Sign in with Apple JS, and later iOS) its lowercase hex
SHA-256 (a small common `Sha256`); Pynapli always gets the raw nonce. The server spends the nonce on
every answer once the token checks pass (422 included), so every call, retries and the appeal
included, starts with a fresh nonce and a fresh provider sign-in (and Apple's fresh code). Tokens,
codes and nonces are never stored or logged; there is no display-name field, and the provider's
name is never used.

**Unknown identity (`422 SOCIAL_SIGNUP_NEEDS_AGE_GATE`).** The stepper opens on the birthday with
the provider remembered (in memory only), then Policies. Accept starts a second attempt (a new
nonce and a new provider token: the first nonce is spent) carrying `birthdate`, `confirmedAdult`,
`acceptedTerms` and `acceptedPrivacy` under the email sign-up's field names. Success lands on
Location -> Your profile -> grid, with the resume flag set exactly as after an emailed code. No
email, password or code step, so the progress dots show four steps. The 18+ stop works as for
email (sticky for a day; a provider tap during a live stop opens the stop), back steps Policies
-> Birthday -> welcome, and leaving, cancelling, signing out or the stop forget the provider with
every other answer. If the provider turns out to be unavailable at Accept, the stepper carries on
at the email account step with the answers kept.

**Answers.**

| Server answer | App |
|---|---|
| `404 SOCIAL_SIGN_IN_UNAVAILABLE` | every button hidden |
| `401 INVALID_SOCIAL_TOKEN` | "We couldn't confirm that sign-in. Try again." |
| `503 SOCIAL_SIGN_IN_TEMPORARILY_UNAVAILABLE` | "Google sign-in isn't available right now. Try again in a few minutes." |
| `403 ACCOUNT_NOT_ACTIVE` | the sign-in form with the server's message and the appeal form; "Continue with Google to send" proves the account with a fresh nonce + provider sign-in to `POST /v1/auth/account-appeal/social/{provider}` `{idToken, nonce, reason}` (same `AppealDto` as the email appeal; `409 ACCOUNT_NOT_RESTRICTED` and `404 SOCIAL_ACCOUNT_NOT_FOUND` are worded). Typing an email or password switches back to the email appeal. |
| `409 SOCIAL_EMAIL_HAS_ACCOUNT` (either call) | the sign-in form, with "An account already uses this email. Sign in the way you usually do, then add Google in Settings." (Apple likewise). Nothing is linked. |
| age-gate answers (`AGE_RESTRICTED` and the rest) | the server's message on the Policies step |
| provider cancelled | nothing shown; the step stays as it was |
| provider unavailable on this device | that button is removed |

**Settings > Sign-in methods** (Profile hub, Account section). Shown only when a provider is
offered or linked. Lists the password (from `hasPassword`; the `email` method in the list is that
line, never a provider row) and each provider (added, with the server's masked `emailHint`, or
not), with Add and Remove. Add runs the same nonce + provider attempt against
`POST /v1/auth/identities/{provider}`, whose `200 LinkedIdentitiesDto` replaces the list (`409
SOCIAL_IDENTITY_IN_USE`: "That Google account is already used to sign in to another Pynapli
account."; `409 SOCIAL_PROVIDER_ALREADY_LINKED`: "This account already has a Google account added.
Remove it first to add a different one."; `400 INVALID_SOCIAL_TOKEN`, a 400 so the session refresh
never replays a spent nonce). Remove calls `DELETE /v1/auth/identities/{provider}` and refetches the
list (`409 LAST_SIGN_IN_METHOD`: "This is your only way to sign in. Add another sign-in method
before removing it."; `404 SOCIAL_IDENTITY_NOT_LINKED` just refreshes). Reset on sign-out. Linking
from here is the only way a provider joins an existing account.

**Change password** shows only when `GET /v1/auth/identities` says `hasPassword: true`. The hub
fetches that list on every open, whatever the providers (so email-only accounts keep the row); until
it has answered (or if the call fails) the flag is unknown, and unknown hides the row. An account that signs in
with Google / Apple alone is offered no way to set a password for now (out of scope).

**Sign-out** also clears the provider's own "signed in" memory (Credential Manager
`clearCredentialState`, GIS `disableAutoSelect`).

**Web specifics.** Client ids live in `index.html` (`__PYNAPLI_GOOGLE_CLIENT_ID__`,
`__PYNAPLI_APPLE_SERVICES_ID__`, `__PYNAPLI_APPLE_REDIRECT_URI__`), so a deploy sets them without a
rebuild. No third-party script loads until the config switches a provider on. Because GIS only
issues ID tokens from its own rendered button and Apple's popup needs a live click, the Compose
button fetches the nonce and then opens a small layer holding the provider's official button: one
extra click on the web. Esc, Cancel or a backdrop click cancels. Hosting headers (CSP origins,
`Cross-Origin-Opener-Policy: same-origin-allow-popups`) are in WEB_PWA_GAMEPLAN.

**Privacy notes.** An Apple "Hide my email" relay address can't be matched by "Hide from people
you know"; the privacy copy must say so (plan decision). The provider address is shown only in
Sign-in methods.

## Email Sign-up (Membership Privacy)

Founder decision (2026-11): the worst outcome for a member is someone they know confirming they
have an account. Sign-up must prove the person owns the address and must never reveal whether an
address is registered. Built 2026-11-19 (`EmailSignupService`, V118); this section is the sign-up
half of "Membership Privacy (no account oracles)" above.

### Flow

1. `POST /v1/auth/email/signup` validates the request (format; **one strict address**: exactly one
   `@`, no whitespace, control characters, commas, semicolons, angle brackets, double quotes or
   backticks (an apostrophe is fine in the local part: `o'brien@example.com`), local part
   at most 64 and whole address at most 254 characters, a dotted domain of letters/digits/hyphens;
   10+ character password that is not on the common-password list (`PasswordRules`, shared by client
   and server, checked case-insensitively before any address lookup; judged after NFKC
   normalisation on the server, trimmed, length in code points, blank refused as too short; the
   client pre-check has no NFKC in common Kotlin, so the server may still refuse a look-alike, with
   the same copy; the hash is of the password as typed); the age gate; 18+/Terms/Privacy acceptances; those errors are about the
   request, not the address) and then answers **202 with the same `EmailSignupStartedDto`** for every
   valid request: `{verificationRequired, signupToken, codeLength, codeExpiresInSeconds}`. The token is
   random for everyone. On the request the server does the same work for any address: rate limits,
   validation, one password hash, one random token, one queued job. It never looks the address up.
   The strict check applies to new sign-ups only: sign-in and reset keep the old check, so an existing
   account whose stored address would fail it still gets in.
2. Off the request path (the application background scope through a bounded launcher: at most 4
   jobs at once and 1000 waiting, past that a job is dropped, which only means no email; the answer
   never changes):
   - **New address:** its own pending sign-up (`pending_email_signups`, one row per sign-up token)
     holding the email hash, password hash, birthdate, acceptance time and versions, the token hash
     and the code hash; then the code by email, to the **normalised** address. Another sign-up for
     the same address (another device, or someone else) gets a row of its own; it never replaces
     the first. At most 20 live rows per address: past that a sign-up is refused silently, never
     evicting an earlier one.
   - **Address with an account** (any status but deleted, as sign-in treats them; banned and
     suspended included): a neutral "someone tried to create an account with this address; sign in
     or reset your password" email. Nothing is created or changed.
   - **Deleted account's address:** treated as new, as before (deletion frees the address).
3. `POST /v1/auth/email/signup/verify` with email, code and the token. It first **spends one attempt**
   in a single statement that always updates exactly one real row: the live sign-up for (address,
   token), or, when there is none, one of a **pool of 64 permanent placeholder rows** picked at random
   (created by V118; they never expire, and their hashes have the real format and length but hash
   fixed strings that are never valid inputs, so comparisons run over the same length and match
   nothing). Only then is the code compared, and only if that attempt was within the budget.
   Success creates the account from the pending row in one transaction, with exactly the rows sign-up
   always created (user, email identity, profile, discovery settings) plus `users.email_verified_at`,
   deletes every pending row of the address, and returns the session. Every failure (wrong code,
   wrong token, unknown address, a member's address, expired, already verified, budget spent, lost
   race) answers the same `400 INVALID_SIGNUP_CODE`; all but a lost race after a correct code did the
   same work: the one attempt write on one row.
4. `POST /v1/auth/email/signup/resend` with email and token: always `202 {sent: true}`, and the
   request does no database work at all. Off the request path, only a live sign-up whose token matches
   and whose guesses are not yet spent gets a new code; attempts are never given back.
5. No email provider configured: sign-up and resend answer `503 SIGNUP_UNAVAILABLE` ("Creating an
   account by email isn't available right now. Contact support@pynapli.com.") for every address
   before doing anything (fail closed; same as reset's `PASSWORD_RESET_UNAVAILABLE`).

The token closes a takeover: without it, someone who knows the address could start their own
sign-up for it, wait for the owner to type a code, and own an account with their password. With it,
only the device that started a sign-up can finish or re-code it, and guesses only spend the budget of
the sign-up whose token they carry, so a stranger can't burn the owner's attempts.

### Codes, guess budget and limits

- Code: 6 digits from `SecureRandom`, stored as `SHA-256(pendingId:code)`, valid 30 minutes.
- **Guess budget:** 5 attempts per pending sign-up for its whole life, spent atomically before each
  comparison (N parallel guesses get N distinct attempt numbers; only numbers 1 to 5 are compared;
  completion re-checks the budget). A sign-up gets at most 3 codes (the first plus two resends); a
  resend never restores attempts. The pending sign-up lives 24 hours.
- **Worst case for an attacker** who starts sign-ups for an address with no account, hoping to own a
  verified account on it: each sign-up is 5 guesses at a 1-in-1,000,000 code, so at most 5 x 10^-6
  per sign-up. Each sign-up costs one email, and the address's emails are capped at 20 a day, so at
  most 20 sign-ups x 5 = **100 guesses per address per day, a success chance of at most 10^-4 per
  address per day** (about 3.6% if sustained every day for a year, during which the owner receives
  20 unexpected codes a day). For a member's address the budget is irrelevant: no row exists.
- Visible limits (answer `429 RATE_LIMITED`) key on **address + client IP**: sign-up 10/h, resend
  10/h, verify 15/h; plus per device (sign-up, resend) and per IP at request level (sign-up and resend
  share 30/h; verify 60/h; off in local). Someone elsewhere can't use these to stop the owner.
- "Client IP" in every per-client key (sign-up, resend and verify limits, email caps) is the client's
  network: IPv4 as is, IPv6 bucketed to its /64 (one host usually holds a whole /64), an IPv4-mapped
  IPv6 address as its IPv4 address.
- Silent email caps, counting codes and notices alike, the same for members and non-members, checked
  in order and stopping at the first that is spent: **per (address family, client IP)** 3 per hour and
  6 per day, then **per address family** 20 per day. The address family is the address with any
  `+tag` removed (caps only; `email_hash` is never folded, so existing members are unaffected), so
  `a+1@x.com`, `a+2@x.com`... share every budget. An email refused for one network never counts
  against the family. Over a cap a sign-up is a complete no-op and the answer doesn't change. Resend
  spends the budget only after the token matched.
- **Remaining denial of service (accepted):** one network (one IPv4 address or one IPv6 /64) can no
  longer stop the owner: it gets 6 emails a day for the address, the owner's own network has its own
  budget, and the owner's sign-up can't be replaced or evicted. An attacker with a handful of distinct
  networks (4 or more in a day) can still use up the address's 20 emails, after which the owner's
  *new* sign-ups and resends silently send nothing until the day rolls over. The owner sees the
  attacker's unexpected codes arrive, sees "check your email" with nothing new, and can sign up the
  next day; any sign-up the owner had already started keeps working. Accepted: closing it fully needs
  something like a CAPTCHA or proof of work, which is out of scope.

### Emails

No email template existed (the reset mailer has no provider yet; the local mailer writes only
"timestamp address code"). These set the convention, founder to confirm before a provider goes live
(`SignupEmailWording`): sender name "Account verification"; subjects "Your verification code" and
"Account notice"; no product name, no link, nothing that says what kind of app this is. Code body:
"Your verification code is 123456. Enter it in the app to finish creating your account. It works for
30 minutes. If you didn't ask for this, ignore this email. No account is created without the code."
Notice body: someone tried to create an account with this address, you already have one, nothing
was created or changed, sign in or use "Forgot password?".

### App copy and the device

"Check your email: If {address} can be used for a new account, we've sent a 6-digit code to it. It
works for 30 minutes. If that address already has an account, the email says how to sign in
instead." True for both cases. After "Send a new code": "If this address can be used, a new code is
on its way. Use the newest one." The device keeps the address, the token and the start time in a
`PendingSignupStore` (never the password): encrypted with the session tokens' Keystore cipher on
Android, the platform default cipher on iOS (pass-through until the Keychain phase, like the session
default), **`sessionStorage` on the web** (gone when the tab closes, so the next person on a shared
computer never lands on it), memory only in the dev desktop shell. An app killed before the code
reopens on the code step with the address **masked** (`j•••@g•••.com`); past 24 hours it restarts
cleanly. Signing in any other way, or going back to sign-in from the stepper, drops a waiting sign-up.

Two dead ends have a way out, without any server difference: the app counts its own failed code
submissions for the current sign-up, and after the fifth (the server's budget) the code step says
"That's too many tries for this code. Start again to get a new one." and offers **Start again**
instead of Verify (no further guesses or resends go out). "No email? Start again" is also always on
the code step, for a sign-up whose email work was dropped (then no pending row exists, and a resend
can't deliver anything). Start again goes back to email and password with the same address kept;
the person types the password again (it is never stored). A resumed (masked) address is never put
back in full: Start again, Use a different email, back and the Sign in link all leave the field
empty for it (2026-11-24).

### Still distinguishable

- **By the inbox owner:** which email arrives (a code or a notice). That is the owner's own inbox.
- **Off the request path only:** the queued work differs by membership, but nobody waits on it and
  the request answers first.
- **Verify:** every failure writes one row; which row it is (a real sign-up or a placeholder) is
  not observable. Failures with no live sign-up spread at random over 64 placeholder rows, so a
  flood doesn't queue on one row lock.
- **Success** after a correct code obviously differs from failure, but a correct code proves inbox
  access.
- **Database leak** of `pending_email_signups`: for each row, an *unsalted* SHA-256 of the address
  (the same hash as `users.email_hash`, so a list of candidate addresses can be checked against it),
  which reveals "this address started a sign-up in the last 24 hours and did not have an account",
  and how many sign-ups were started for it. Plus a PBKDF2 password hash, birthdate, acceptance time
  and versions, and hashes of the token and code. Nothing is written for an address that has an
  account, so the table never records "someone tried to join with a member's address". No location,
  profile, IP or device labels.
- Data export and account deletion don't apply: a pending sign-up belongs to no account.

### Existing accounts and later contact blocking

Accounts created before this have `users.email_verified_at = NULL` and nothing is gated on it. A
later contact-blocking feature will only bind accounts with a verified email, so it will need a
verify-on-next-sign-in step for them: after a successful sign-in with `email_verified_at` NULL,
email a code to the address typed at sign-in (it matched the account, so it is the owner's), ask for
it before enabling the feature (not before using the app), and set `email_verified_at` on success.
Not built.

Contact blocking now exists (2026-11-20, TRUST_AND_SAFETY_SPEC "Contact Blocks"). Verify stores the
account's contact token and settles rows naming the address before the first session is returned
(`EmailSignupService.onAccountVerified`); every successful email sign-in does the same
(`AuthService.onEmailSignIn`), which covers accounts verified between V118 and V119. Accounts with
`email_verified_at` NULL are still never bound until the step above is built.

### Dev and QA

Local only: `POST /v1/dev/auth/email/signup` creates a verified account at once through the same
account-creation function as verify (409 for an existing address; rate-limited at 2000/h);
`POST /v1/dev/auth/email/signup/latest-code` returns only the last code the local file mailer "sent"
to an address (nothing about notices). Four locks: `PYNAPLI_DEV_SIGNUP_SHORTCUTS_ENABLED=true` (**off
by default everywhere**; refused at startup in staging/production as `DEV_SIGNUP_SHORTCUTS_FORBIDDEN`),
`PYNAPLI_ENV=local`, the local file mailer (`PYNAPLI_PASSWORD_RESET_MAILER=log`), and per request a
**loopback socket peer with no forwarding header** (`X-Forwarded-*`, `Forwarded`, `Cf-*`, `Via`,
`X-Real-IP` and similar; a tunnel such as cloudflared runs on the same machine, so its peer IS
loopback, but it always adds these headers). Otherwise they are 404.

To seed or run QA: start the server with `$env:PYNAPLI_DEV_SIGNUP_SHORTCUTS_ENABLED = 'true'`, then
run the scripts; they check first and stop with that instruction when the routes are off
(`scripts/lib/PynapliDevSignup.psm1`). The seeds and load tests use the first route;
`scripts/android-onboarding-qa.ps1` types the code from the second. **Demo:** seed with the flag on,
restart the server without it, then run `scripts/start-demo-tunnel.ps1`, which refuses to start
while the server still serves the dev routes.

## Social Sign-in (Continue with Google / Apple)

Founder decisions (2026-11-24, plan Section 5): Google and Apple sign-in are in scope; **no automatic
linking by email**; members link Google/Apple from Settings after signing in; a suspended account that
only signs in with Google/Apple appeals through a fresh provider sign-in; Apple's hidden (relay)
address is accepted, and its effect on "Hide from people you know" is stated below and in the privacy
copy. Server built 2026-11-26 (`auth/social/`, V129), behind `PYNAPLI_SOCIAL_SIGN_IN_ENABLED` (off
until the founder's Google/Apple credentials exist). Wire contract: API_CONTRACT_SPEC "Section 5
contract".

New member's path: Continue with Google → Birthday → Policies (Accept) → Location → Done → grid. No
password, no email code.

### Rules

- **Tokens are verified by the server**, never trusted from the client: signature against the
  provider's JWKS (Google `https://www.googleapis.com/oauth2/v3/certs`, Apple
  `https://appleid.apple.com/auth/keys`), `iss` (Google `https://accounts.google.com` or
  `accounts.google.com`; Apple `https://appleid.apple.com`), exactly one `aud` from the configured
  client ids, `exp` present and future, `iat` at most 5 minutes ahead, `sub` present, and the `nonce`
  claim equal to a server-issued, single-use, 10-minute nonce (Apple: its SHA-256 hex, or raw). The
  nonce is spent atomically right after the token checks pass, so a token gets exactly one answer.
  Library: google-auth-library `TokenVerifier` (already on the classpath for App Check); the key set
  is cached an hour per server instance and refreshed when a token names an unknown key (at most once per 30 s; a kid still unknown after a refresh is ignored for 10 minutes).
- **Accounts are keyed by the provider `sub`**, never by email (Google: "Always use the sub field").
  One identity per provider per account; one account per identity (`UNIQUE (provider,
  provider_subject)`, `UNIQUE (user_id, provider)`).
- **When an address counts as the person's** ("authoritative"): Google: `email_verified` AND
  (`@gmail.com` OR an `hd` claim); Google's own guidance says it is not authoritative otherwise, since
  the address may have changed hands. Apple: `email_verified` (string or boolean) AND not a relay
  address (`is_private_email`, string or boolean, or an `@privaterelay.appleid.com` address; the claim
  is sometimes missing). Only an authoritative address is ever used: its hash goes to
  `users.email_hash` with `users.email_verified_at`, it can produce `SOCIAL_EMAIL_HAS_ACCOUNT`, and it
  binds "Hide from people you know" rows (`onAccountVerified` before the first session; at later
  sign-ins only when it is still the account's own address). Otherwise the account has no address.
- **Stored:** in `auth_identities` the provider, `sub`, a masked hint (`j•••@gmail.com`), the
  provider's `email_verified`, `linked_at`, `last_used_at`, and for Apple the refresh token sealed with
  AES-256-GCM under `PYNAPLI_SOCIAL_TOKEN_KEY` (identity id as associated data) plus its client id. No
  full address, no ID token, no provider name. Logs carry exception classes and HTTP statuses only.
- **Sign-up** for an unknown identity uses the same age gate as email sign-up
  (`validateSignupAgeGate`, same codes and underage answer) and the same account rows
  (`insertAccount`, which `insertEmailAccount` now shares). Without the birthday it answers
  `SOCIAL_SIGNUP_NEEDS_AGE_GATE` and creates nothing. The display name is never taken from the
  provider: a swinger app must not put someone's real name on a profile.
- **Linking** is signed-in only (Settings) and never changes `users.email_hash` or the contact token.
  Unlinking refuses the last sign-in method under a lock on the account row. Unlinking Apple revokes
  its grant.
- **Step-up (SEC-1, 2026-12-10)**: adding a sign-in method, requesting the data export and deleting
  the account need more than a session (API_CONTRACT_SPEC "Step-up re-auth"). A password account
  re-enters email and password in a "Confirm it's you" sheet (Settings > Sign-in methods asks before
  the provider sheet opens); an account without a password needs a session signed in within 10
  minutes and is otherwise told to sign out and in again. After a link confirmed by password, that
  address gets a neutral "new sign-in method" email (`SignupEmailWording.signInMethodAddedBody`).
  Social-only accounts get no email (the server stores no address to send it to). Unlinking is not
  stepped up.
- **Refresh-token reuse (SEC-1)**: a consumed refresh token presented after its 60-second replay grace
  revokes the session (a stolen copy and the real one are both signed out).
- **Status:** a suspended/banned/paused account gets `ACCOUNT_NOT_ACTIVE` after the token proved the
  identity (as email sign-in checks the password first). It appeals through
  `/v1/auth/account-appeal/social/{provider}` with a fresh provider sign-in.
- **Deletion** reads the Apple tokens in the deleting transaction, scrubs every identity (subject
  `deleted:<id>`, hint, flags, sealed token), and revokes with Apple after the commit (`POST
  https://appleid.apple.com/auth/revoke`, ES256 client secret). After deletion the same Google/Apple
  identity is a stranger and can create a new account. The data export lists sign-in methods only.

### Membership privacy analysis

- `SOCIAL_EMAIL_HAS_ACCOUNT` tells the caller "this address has an account". It is only ever answered
  to someone the provider vouches owns the address (authoritative rule above), which is the same
  person email sign-up's notice email reaches. An unverified address, a Google address Google isn't
  authoritative for, and every Apple relay address are treated as having no account.
- `SOCIAL_IDENTITY_IN_USE` (linking) says that Google/Apple identity already signs in somewhere; the
  caller just proved it is theirs.
- Email sign-up stays membership-private: an address held by a Google/Apple account gets the same 202
  and, off the request path, the neutral notice (now worded for every sign-in method), never a code
  (`EmailSignupRepository.addressHasAccount`). Before this, such an address would have been sent a
  code that could never finish.
- The social endpoints themselves take no email, so they are no oracle for third parties: without a
  valid ID token for the identity, every answer is `401 INVALID_SOCIAL_TOKEN`.
- **Apple relay weakens "Hide from people you know".** A member who joins with Hide My Email has only a
  relay address, which nobody knows, so contact blocks naming their real address never match them,
  and they can't be found by it. Accepted (founder decision); say so in the privacy copy. Same for a
  Google account whose address Google isn't authoritative for.
- **Ban evasion through an address-less account.** An Apple relay address or a Google address Google
  isn't authoritative for gives an account with no `users.email_hash`, so it escapes the
  one-account-per-address guard, and bans or contact blocks that key on a real address don't follow
  it. The same person can hold a second account this way (also an existing member signing in with
  such an identity, who gets a new account instead of `SOCIAL_EMAIL_HAS_ACCOUNT`). Mitigations
  outside this flow: device-farm signals at sign-up, moderation by device and behaviour, photo
  verification. Accepted with the relay decision.
- **Apple "stale address".** Apple marks an address verified when the Apple ID was set up with it.
  If that third-party address later changes hands, the Apple ID holder (no longer its owner) still
  presents it as verified and can learn whether that address now has an account
  (`SOCIAL_EMAIL_HAS_ACCOUNT`). Google's authoritative rule avoids this for Google; Apple offers no
  equivalent signal. Small and accepted: it needs control of an Apple ID set up with that address.
- **The JWKS key cache is per server instance**: each replica fetches and refreshes Google's and
  Apple's keys on its own (one fetch per hour, plus at most one refresh per 30 s on an unknown key;
  kids still unknown after a refresh are ignored for 10 minutes). A rotation can therefore reach the
  replicas at slightly different times; a token rejected for an unknown key on one replica is accepted
  once that replica refreshes.
- Residuals: the answers for an unknown identity (`422` vs `409`) differ, but only to the identity's
  proven owner. Apple revocation is best-effort and not retried (the token is already scrubbed when it
  runs); a failure is logged by status only. The Apple code exchange runs off the request path; if it
  fails, that Apple identity has no stored grant until a later sign-in supplies a new code, and
  deletion can't revoke it. If it finishes after the identity was unlinked or the account deleted,
  the fresh grant is revoked at once instead of stored.

### Not built / founder track

- Client: buttons, Credential Manager (Android), Google Identity Services + Sign in with Apple JS (web,
  plus the CSP), iOS (waits for the Xcode project and Keychain).
- Credentials: Google OAuth web + Android clients, Apple Services ID with return URL, the .p8 key, the
  relay email sender; then a live verification run.
- Apple server-to-server notifications (consent revoked, account deleted at Apple) are not handled.

## Deferred Until Profile Edit

- Bio.
- Prompts.
- Additional photos.
- Private album.
- Detailed lifestyle tags.
- Logistics.
- Partner linking.
- Advanced privacy.

## Photo Step

Rules:

- Optional at signup.
- One photo initially.
- Crop tool.
- Moderation pending state.
- Honest nudge: profiles with photos get seen more.
- No guilt-heavy copy.

## Permissions

Location:

- Ask after value is explained.
- Use while-in-use.
- Required at sign-up (LOC-1, founder 2026-12-08): no Skip and no skip-cost line. The OS asks once;
  `OnboardingStateHolder.continueFromLocation(sentLocation)` moves on only with the server's answer
  to a send (`LocationUiState.currentLocation`), so a refusal, services off or a failed fix keeps the
  member on the step. While waiting it shows the share button; after a refusal (plain or for good) or
  with services off, the reason line plus "Open Settings"; after a refusal for good where the platform
  can open Settings (Android, iOS), Settings only. Web and the desktop dev shell keep the button (a
  page cannot open its site settings; the hint ends with tapping it again). A server-side "skipped"
  path stays harmless: nothing on the client can reach it now. The rules are one pure function,
  `locationStepControls` (`LocationStepControlsTest`).
- LOC-1 fix round 1: an ask that ended with no fix (no provider answered, the browser had no position)
  shows why ("We couldn't get your location. Check that location is on, then try again.", on the web
  naming the device setting that lets the browser use location) and the button reads "Try again". A
  browser without the Geolocation API says "Your browser can't share your location. Try another
  browser or the app." Never a skip.
- Android "blocked for good" (Settings only) needs the rationale to go from true before the ask to
  false after it (the second "Don't allow"), or a result with no dialog shown (under 300 ms). A
  dismissed dialog is a plain refusal: Share stays, with Open Settings.
- If denied, show useful empty state and Settings link. Implemented (2026-11-24, Section 1; LOC-1):
  `LocationUiState.blockedReason` is set when asking again cannot help, `permissionDenied` after any
  refusal, and `LocationAccessHelp` (Location step, Grid and Swipe location-required states) shows the
  way back (on the Location step also after a plain refusal):
  - Android: "Open Settings". A refusal after which neither location permission has a rationale
    to show opens app details; no enabled provider (services off) opens location source settings
    (`AndroidLocationSettingsOpener`, behind the shared `LocationSettingsOpener` interface).
  - Web: a browser refusal is treated as blocked (browsers remember it per site), and the screen
    explains where the site setting is; a page cannot open it.
  - iOS: "Open Settings" opens this app's page in Settings (`IosLocationSettingsOpener`,
    `UIApplication.openSettingsURLString`; iOS has no public link to the device-wide switch). iOS never
    prompts twice, so the Swift shell reports a refusal as blocked for good. Type-checked only.
  - Desktop dev shell: nothing extra (fixed coordinate).
  - Coming back from Settings (LOC-1): the shell retries the unanswered ask on its own once the
    permission is granted (`locationRetryOnReturnAllowed`: signed in, permission granted, no fix
    running, the last ask ended with an error or a blocked reason), with progress shown, which clears
    the stale error and blocked reason. On the Location step a successful send moves on by itself.
    Without the permission nothing happens: no prompt, no new error. Android on `onStart`, iOS on
    the edge to authorized (at `startRealtime` and whenever CoreLocation reports the grant, which can
    arrive after `didBecomeActive`; a grant also lifts "blocked for good", so Share shows again), web
    on the tab becoming visible after the Permissions API reports `granted`. Every fix is tied to the
    account that asked (`LocationStateHolder.beginFix`): signing out cancels or drops it and clears
    the error, so the next account starts clean and is never asked mid-stepper by a stale retry.
  - A sign-up resumed after the app closed still reopens on Profile (simplest). An account that
    reaches the Grid without a server location is healed there (GRID_IMPLEMENTATION_SPEC, Location
    Strategy, silent heal) or, without the permission, shown the location card.
- A plain first refusal keeps the existing copy and the share button, which can ask again, and now
  also offers "Open Settings".

Notifications:

- Ask after explaining messages/matches/invites.
- Ask after the first grid, not during sign-up (the session already exists on the Location step,
  which is where the prompt used to land). `NotificationAskTiming` gates the Android prompt: it
  opens once, after about 20 s of Grid on screen while the app is in the foreground (added up
  across tab switches) or when the first conversation opens, whichever comes first. The
  device-local "already asked" preference still limits it to one OS prompt per install.
- If denied, app still works.

## Post-Signup Nudges

Use non-blocking nudges:

- Add a photo.
- Add lifestyle tags.
- Complete profile.
- Link partner.

Rules:

- Dismissible.
- Stop after a small number of sessions.
- Deep-link to relevant edit section.
- System permission asks follow the same spirit: the notification prompt waits for the first grid
  (Permissions above), so the sign-up session never ends on an OS dialog.

Returning members (2026-11-24, Section 1, plan G1): with a stored session, launch goes straight to
the shell and paints the cached grid; `GET /v1/me` checks the session in the background
(`AuthStateHolder.restoreSession`). A terminal answer (revoked, refresh rejected, account not
active) signs out with "Your session ended. Please sign in again."; a network error keeps the member
in with what is cached. A session stored without an access token is still checked before anything
shows. If the stored session turns out to belong to another account (signed out and back in as
someone else in another browser tab), this tab's session ends the same way; it never adopts the
other account. The web shell also listens for the session key's `storage` event, so a live tab
reacts the moment another tab signs out or switches account (`AuthStateHolder.onStoredSessionChanged`).
A member's own logout never shows the "session ended" notice, even if a request racing it was
rejected. The resume decision for an interrupted sign-up is unchanged: it reads the device-local
progress store in `OnboardingStateHolder.onSessionReady`, which App.kt calls once the session has
settled, now simply sooner. Signing out also resets the location holder, so the next account on the
device gets its own Location step and its first fix is always sent.

## Profile Completeness

Use completeness internally for ranking and gentle nudges.

Do not:

- Publicly shame incomplete profiles.
- Hard-block core usage solely for incomplete optional fields.

## Edge Cases

- App closed mid-signup: before the emailed code, reopen the code step for that address (expired
  after 24 hours: start over); after it, resume last completed step.
- Social account reused: log into existing account (keyed by provider `sub`). A new Google/Apple
  identity whose verified address already has an account is told to sign in the usual way and link it
  in Settings; it is never linked automatically.
- Photo upload fails: retry or skip.
- Verification fails in required market: retry/support.
- Location denied: the Location step holds, with the reason and Open Settings (LOC-1). An account
  without a server location that reaches the Grid (a resumed sign-up) sees the location-required
  state, or is healed silently when the permission is already granted.

## Implementation Checklist

- [ ] Partial: email auth is implemented; social auth (server and client) is built behind a flag, not yet live.
- [x] SEC-1 account takeover hardening (2026-12-10; written, not yet built or run): reset codes spend an attempt atomically before each compare; reset and login budgets key on address + client network (IPv6 /64); request-plugin rules match the routed path; a junk bearer gets the anonymous ceiling; refresh-token reuse revokes the session (V175); step-up for link, export and deletion with a client "Confirm it's you" sheet; birthdate lock (V176). Review round (same day): reset handles + 8-digit codes + silent issuance caps (V177), stepped-up export link, password-approved export/delete notices, export budget charged on creation, expired-token and refresh ceilings, consumed-token pruning (V178), cross-tab web refresh lock, "Sign in again" for stale social-only sessions, read-only verified birthdate. Tests: `PasswordRecoveryIntegrationTest`, `RequestRateLimitPluginTest`, `AuthServiceTest`, `RefreshRotationIntegrationTest`, `ReauthIntegrationTest`, `BirthdateLockIntegrationTest`, `SocialSignInIntegrationTest`, `ProfileHubStateHolderTest`, `SocialSignInTest`, `SocialAuthDtosTest`.
- [x] Social sign-in server (2026-11-26, Section 5; written, not yet built or run): V129, verified Google/Apple ID tokens with single-use server nonces, age-gated sign-up through the shared account insert, `SOCIAL_EMAIL_HAS_ACCOUNT` only for a provider-verified owner, Settings linking/unlinking with a last-method guard, social appeal, Apple code exchange and revocation on unlink and deletion, sign-in methods in the export, neutral notice for social-only addresses on email sign-up, rate limits, flag off by default. Tests: `SocialIdentityVerifierTest`, `SocialSignInIntegrationTest`, `ServerConfigValidationTest`. Open: client, credentials, live run, adversarial review.
- [x] Continue with Google / Apple, client (2026-11-26, behind the server flag; see "Continue with Google / Apple: client"): `:shared` DTOs, `AuthApi`/`AuthRepository`/`SocialIdentityRepository`; the `SocialSignInProvider` seam in every shell graph (Android Credential Manager for Google; web GIS + Apple JS; iOS and desktop unavailable); welcome and sign-in buttons; the social sign-up path through Birthday and Policies; Settings > Sign-in methods; `SocialSignInTest` (composeApp) and `KtorSocialAuthApiTest` (shared). Open: live runs need the founder's OAuth clients (PATH_TO_TESTERS A10); iOS waits for D1/D2; no provider button shows until the founder drops in Google's and Apple's official logo files and flips their guards; social-only appeals go through a fresh provider sign-in (`POST /v1/auth/account-appeal/social/{provider}`).
- [x] Android secure token storage: the persisted session is encrypted at rest with a non-exportable AndroidKeyStore AES-256-GCM key (`SessionTokenCipher` expect/actual; `enc1:` format), legacy plaintext rows upgrade on first read, and an undecryptable value surfaces as a signed-out session. Proven on-device by `scripts/android-secure-token-qa.ps1` (ciphertext in the SQLite DB+WAL, no plaintext token JSON, session survives restart). iOS Keychain actual lands with the iOS phase (pass-through until then, per the Android production gameplan scope, now [archived](archive/ANDROID_PRODUCTION_GAMEPLAN.md)).
- [x] Signup progress saved: signup arms a device-local resume flag pinned to the signing-up account (`OnboardingProgressStore`, deliberately separate from the server-synced `AppSettings` blob); next launch re-enters the stepper at the consolidated "Your profile" step with the saved display name prefilled. A different account signing in on the same device never inherits the stepper.
- [x] Gender is required on the "Your profile" step and existing members without one get the "Pick your gender" screen (S2-4c, 2026-12-03; `OnboardingStateHolderTest`, `GenderGateStateHolderTest`; onboarding QA picks a gender). Written, not yet built or run.
- [x] Skippable photo (the consolidated "Your profile" step uploads to the profile album with moderation-pending honesty copy, or skips). Tags/looking-for are deferred entirely to profile edit by design — nothing to skip at signup.
- [x] Membership-private, verified email sign-up (see Email Sign-up): same answer and request work for every address, emailed 6-digit code, token-bound verify, equalised failures and resend, silent per-address email caps, fail-closed without a mailer, `users.email_verified_at` for new accounts, resume at the code step, local-only dev shortcuts for seeds/QA. Needs a real email provider before anyone can sign up outside local development (PATH_TO_TESTERS).
- [x] Age gate before access for email signup: birthday (phone wheel, or typed DD/MM/YYYY) before any account data is collected (calendar-strict validation, underage stop screen), explicit 18+ confirmation, and Terms+Privacy acceptance on the dedicated Policies step required before the session is created.
- [x] Permission-denied onboarding QA: location step asks after value is explained, with a denial holding the step (LOC-1: no Skip; the script asserts Open Settings and no "Skip for now"); a force-stopped sign-up resumes on Profile and reaches the grid's location-required state; notification permission unchanged (post-signup prompt + denied QA already covered). `scripts/android-onboarding-qa.ps1` covers signup happy path (typed DOB, policies Accept), denied location, force-stop resume, and nudge show/dismiss on the emulator.
- [x] LOC-1 (2026-12-08, built, gates and emulator QA not yet run): location required at sign-up, no Skip; the step advances only after a send; Open Settings after any refusal (Settings only once blocked for good where it can open); retry on return when the permission is now granted; silent heal of `LOCATION_REQUIRED` on the Grid; iOS Open Settings. Tests: `OnboardingStateHolderTest`, `SilentLocationRefreshRuleTest`, `LocationStateHolderTest`, `SwipeStateHolderTest`. Fix round 1 (2026-12-09, built, not compiled or run): one account guard for every fix, Android dismissed-dialog and services checks, "Try again" with a reason, heal from Swipe too, Swipe re-deal per send, iOS retry on the authorization edge and the Swift contract (IOS_BRINGUP_PLAN step 4); `LocationStepControlsTest` and heal-trigger tests added.
- [x] First grid uses signup data: the location submitted at the Location step feeds the distance-ordered first grid; DOB drives display age.
- [x] Post-signup nudges are bounded: add-a-photo grid banner, dismissible, capped at 3 impression sessions, skipped in the signup session itself, deep-links to Media Albums. (Tags/complete-profile/partner-link nudges remain future work.)

- [x] Acceptance harness that proves faces (2026-11-24, onboarding + first grid plan Section 0): `scripts/android-onboarding-qa.ps1 -LocationPath both|denied|allowed` adds a location-allowed path (permission granted, emulator fix in the seeded area) that fails on "Use current location" and passes only when real grid cards render (seeded names, or at least 6 card text nodes when earlier QA accounts in the cell outrank them); `scripts/web-qa.ps1 -AuthWalk on|only|off` walks sign-up (emailed code from the dev mailer, granted geolocation) to a grid of real members, Log out, and sign-in back to the grid. `PynapliPerfMarks` logs `create_account_tap`, `account_submit` and `first_grid_card` once per process (Android logcat tag `PynapliPerf`, web `performance.mark('pynapli:*')`, no member data). **Baseline (scripted, includes typing and the code lookup; compare only against the same script):** Android API 36 emulator: landing tap to first card 89.8 s, Account step to first card 33.2 s. Web (phone viewport): 52.4 s and 18.7 s. Bugs B1 to B4 and the photo-nudge race are reproduced as ignored failing tests in `OnboardingStateHolderTest`, `LocationStateHolderTest` and `GridStateHolderTest`, and B1 as a KNOWN web QA check; each fix removes its `@Ignore`. B5 (splash jump) and B6 (back closes the app mid-sign-up) are emulator-only.
- [x] Section 1, part A (2026-11-24, smooth sign-up and sign-in; client plus the password rule): welcome landing with the legacy create-account form removed (B1 at the root; auth mode resets on sign-out and on leaving the stepper; both B1 repros un-ignored, the web QA B1 check is now a real check); the stepper holds the screen while a resume decides and the shell holds the grid until `onSessionReady` has decided the session (B3, un-ignored); the add-a-photo nudge reads an in-memory flag set before the session exists, so it can't arm in the sign-up session (un-ignored); back steps through the stepper on Android and per-step browser history on the web (B6, `PynapliHistoryPlanner`); phone birthday wheel with typed fallback; autofill content types, Next/Done/Enter, first-field focus, backspace through the typed birthday, code auto-submit, resend countdown, Sign in on the code step, the reset code shown in the clear, photo preview and Done on Profile, policy links in a tab; password minimum 10 with the shared common-password list (`PasswordRules`; `PASSWORD_TOO_COMMON`, never on sign-in). Part B (location reset, grid prefetch reuse, splash, Location copy and Settings link, notification timing, non-blocking `/me`, location refresh on resume) is tracked separately. Open: iOS policy links still open Safari (SFSafariViewController needs a Mac); backspace-to-previous on Android soft keyboards depends on the IME sending the key for an empty field.
- [x] Section 1 part B (2026-11-24, client only): location reset on sign-out (B2) and the grid joining the Location step's load (B4), both Section 0 repros un-ignored; one centred splash on both Android boot stages (B5, emulator check); skip-cost copy and the Settings way back on the Location step and empty grid; the notification ask moved after the first grid; returning members straight to the shell with `/me` in the background (G1); silent resume location refresh, sent only on a new cell (G7). Tests: `LocationStateHolderTest`, `GridStateHolderTest`, `AuthStateHolderTest`, `NotificationAskTimingTest`.

## Do Not Implement

- Do not force explicit lifestyle tags at signup.
- Do not require partner linking during onboarding.
- Do not block first grid for optional photo.
- Do not nag indefinitely.
