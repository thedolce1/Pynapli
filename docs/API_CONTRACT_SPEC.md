# Pynapli API Contract Spec

Conventions and behavioral contracts for the Ktor API. **The route list is the code**
(`server/src/main/kotlin/com/pynapli/server/**/*Routes.kt`, client side `shared/network/*Api.kt`), and
every route file's auth class is in [SECURITY_ROUTE_MATRIX.md](SECURITY_ROUTE_MATRIX.md). This file
keeps the rules a route list can't show.

> Ktor is the authority. Clients request actions; Ktor validates, applies policy, persists state and
> emits events.

## Principles

1. All product-critical state is server-authoritative.
2. Every authenticated endpoint requires a valid session (opaque bearer token).
3. Privacy, block, subscription and risk policy are enforced server-side.
4. Cursor pagination for live feeds; never offset pagination for Grid, Activity, Messages or Swipe
   decks.
5. Idempotency keys for purchase and action endpoints.
6. **Never expose internal risk scores, exact location, or moderation internals** (admin reasons,
   audit metadata, moderator notes) to normal clients.
7. DTOs are minimal per surface. Shared DTO nullables default to `null` (guarded by
   `SharedDtoNullDefaultsTest`).

## Transport and headers

- JSON over HTTPS, `kotlinx.serialization`, versioned under `/v1`.
- Requests: `Authorization: Bearer <access_token>`, `X-Firebase-AppCheck: <token>` when App Check is
  available, and `X-Pynapli-Platform: android|ios|web|desktop` (SEC-5: without a token, only a platform the
  server exempts, iOS and web until their App Check providers ship, passes a mutation). Responses carry `X-Request-Id`.
- Idempotency keys travel in the body (`actionId` for swipe actions, `clientIdempotencyKey` for
  messages and similar mutations).
- Rate-limited requests answer `429 RATE_LIMITED` with `Retry-After`.

## Errors

`ApiErrorDto(code, message, requestId, details)` (`shared/src/commonMain/kotlin/com/pynapli/shared/network/dto/ApiErrorDto.kt`). Messages are
user-safe; `details` never exposes policy thresholds, risk scores or internals. Common codes:
`UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `VALIDATION_ERROR`, `RATE_LIMITED`,
`ENTITLEMENT_REQUIRED`, `VERIFICATION_REQUIRED`, `ACTION_LIMITED`, `CONFLICT`, `STALE_STATE`.

## Surface contracts

### Auth sessions (`POST /v1/auth/refresh`)

- Access and refresh tokens are opaque and server-owned. A refresh rotates both: the presented
  refresh token is exchanged for new tokens **exactly once** (compare-and-swap), even when several
  requests present it at the same moment.
- The exchange is **idempotent for 60 seconds** (`AUTH_REFRESH_REPLAY_GRACE`). Presenting the token
  a rotation just consumed again — the first response was lost, or another tab won the race — returns
  the **same** access and refresh tokens that rotation issued. Nothing new is minted and the session
  is not extended. Only the single most recent previous token of a live session qualifies; a token two
  rotations old, a revoked or expired session, or a retry after the grace answers
  `INVALID_REFRESH_TOKEN`, and an account that is no longer active answers `ACCOUNT_NOT_ACTIVE`, as
  a normal refresh does.
- The server stores only token hashes, so it keeps the issued tokens sealed (AES-256-GCM) under a key
  derived from the consumed refresh token, which it never stores. Revocation clears the seal.
- Clients keep the stored session on a transient refresh failure (network, 5xx) and retry with the
  token they hold; they clear it only on `INVALID_REFRESH_TOKEN`, `ACCOUNT_NOT_ACTIVE` or a 401 that
  the refresh path has already judged terminal.
- Reuse detection (SEC-1): a refresh token that a rotation consumed, presented again inside its own
  60 s grace, is replayed (if it is the most recent previous token) or refused with
  `INVALID_REFRESH_TOKEN`, and nothing is revoked. Presented once that grace has ended, it answers
  `INVALID_REFRESH_TOKEN` **and revokes that session**: both holders are signed out and must sign in
  again. An unknown token revokes nothing. Consumed-token records are pruned once they are older than
  the refresh-token lifetime. The web client serialises refreshes across tabs (Web Locks) so tabs
  sharing one session never present the same token twice.

### Step-up re-auth (SEC-1)

`POST /v1/auth/identities/{provider}` (`LinkSocialIdentityRequestDto.reauth`), `POST
/v1/account/data-export` (optional body `DataExportRequestDto {reauth}`), `POST
/v1/account/data-export/link` (same body) and `POST /v1/account/delete`
(`DeleteAccountRequestDto.reauth`) need more than a session. `reauth` is `ReauthCredentialsDto {email,
password}`; both DTOs redact it in `toString`. The field is optional, so older bodies still decode.

- Account with a password: no `reauth` is **`403 REAUTH_REQUIRED`**; an address that isn't this
  account's or a wrong password is **`403 REAUTH_FAILED`** (one answer for both). Checks are budgeted
  `AUTH_REAUTH` 10/h per account (`429 RATE_LIMITED`).
- Account without a password (Google / Apple only): `reauth` is ignored; the session must have been
  signed in within 10 minutes, else **`403 RECENT_SIGN_IN_REQUIRED`** (sign out and in again). A
  refresh keeps the original sign-in time.
- 403, never 401, so clients don't refresh and replay. The link step-up runs before the provider token
  and nonce are used, so a retry after `REAUTH_REQUIRED` can resend them. After a link that a password
  confirmed, the confirmed address gets a "new sign-in method" email (best effort, off the request).
- Data export link (SEC-1 review): `GET /v1/account/data-export` and the `POST` that creates an export
  answer `AccountDataExportDto` **without** `downloadUrl` (status only). `POST
  /v1/account/data-export/link` returns the ready export with its `downloadUrl` behind the step-up above,
  or `404 EXPORT_NOT_FOUND` when no export is ready. The `DATA_EXPORT` budget (5 a day per member,
  `429 RATE_LIMITED`) is charged only when an export is actually created, never by a refused step-up.
- After an export or a deletion that a typed password approved, that address gets a neutral notice
  email (best effort, off the request). A fresh Google/Apple sign-in sends none.

### Password reset (`POST /v1/auth/password/reset-request`, `/reset`)

- `reset-request` (`{email}`) answers `200 PasswordResetRequestedDto {sent: true, resetRequestId}` for
  every valid address, member or not, within or past the silent issuance caps; `503
  PASSWORD_RESET_UNAVAILABLE` without an email provider; `429 RATE_LIMITED` past the per-network budget.
- `reset` (`PasswordResetDto {email, code, newPassword, resetRequestId}`) needs the handle of the request
  that sent the 8-digit code; every failure is `400 INVALID_RESET_CODE`. `resetRequestId` is optional in
  the DTO only so old bodies decode; without it no code matches. Rules: ONBOARDING_AUTH_SPEC.

### Email sign-up (`POST /v1/auth/email/signup`, `/verify`, `/resend`)

Membership-private and verified ([ONBOARDING_AUTH_SPEC.md](ONBOARDING_AUTH_SPEC.md#email-sign-up-membership-privacy)).

- `POST /v1/auth/email/signup` (`EmailSignupRequestDto`, unchanged) answers **`202
  EmailSignupStartedDto`** `{verificationRequired: true, signupToken, codeLength: 6,
  codeExpiresInSeconds: 1800}` for every syntactically valid request, whether or not the address has
  an account. **No session.** Request errors are unchanged (`INVALID_EMAIL`, now also for anything but
  one strict address, `PASSWORD_TOO_SHORT` (under 10 characters), `PASSWORD_TOO_COMMON` (on the
  shared common-password list, `PasswordRules` in `:shared`, checked case-insensitively; also on
  password reset and change, never on sign-in), the age-gate and acceptance codes, `RATE_LIMITED`);
  `EMAIL_ALREADY_EXISTS` is never returned here any more. `503 SIGNUP_UNAVAILABLE` when no email provider is configured (for everyone).
- `POST /v1/auth/email/signup/verify` (`EmailSignupVerifyRequestDto` `{email, code, signupToken,
  deviceId?, platform?, appVersion?}`) answers `200 AuthSessionDto` (the session sign-up used to
  return) or `400 INVALID_SIGNUP_CODE` for every failure.
- "Hide from people you know" (authenticated; [TRUST_AND_SAFETY_SPEC](TRUST_AND_SAFETY_SPEC.md#contact-blocks-hide-from-people-you-know)):
  `GET /v1/me/contact-blocks` → `200 ContactBlockSummaryDto {count, maxAddresses}`;
  `POST /v1/me/contact-blocks` and `POST /v1/me/contact-blocks/remove` (`ContactBlockAddressRequestDto
  {email}`) → `204` whether or not the address belongs to a member, was already added, or (remove) was
  ever added; `DELETE /v1/me/contact-blocks` (remove all) → `204`. Errors are about the request only:
  `400 INVALID_EMAIL`, `409 CONTACT_BLOCK_LIMIT_REACHED` (1,000), `429 RATE_LIMITED` (100 adds a day,
  `BLOCK_OR_HIDE` per request). No list endpoint exists.
- `POST /v1/auth/email/signup/resend` (`EmailSignupResendRequestDto` `{email, signupToken,
  deviceId?}`) always answers `202 EmailSignupCodeResentDto {sent: true}`.
- Old clients: there has been no store release, so no installed production client exists. A debug
  build from before this change decodes the 202 body as `AuthSessionDto`, fails, and shows its generic
  network error; no account is created and it can't proceed. The body deliberately has no
  `accessToken`, so the shared client can't mistake it for a session.
- Local development only, off by default, and only for a direct loopback request with no forwarding
  header (404 otherwise): `POST /v1/dev/auth/email/signup` (verified account at once,
  `AuthSessionDto`, 409 `EMAIL_ALREADY_EXISTS` for an existing address) and `POST
  /v1/dev/auth/email/signup/latest-code` (`{email}` -> `DevSignupCodeDto {code?}`; codes only).

### Continue with Google / Apple

#### Section 5 contract (2026-11-26; server built, behind a flag)

Rules and privacy analysis: [ONBOARDING_AUTH_SPEC.md](ONBOARDING_AUTH_SPEC.md#social-sign-in-continue-with-google--apple).
DTOs: `shared/.../network/dto/SocialAuthDtos.kt`. Off unless `PYNAPLI_SOCIAL_SIGN_IN_ENABLED=true`.

**Config** (server env): `PYNAPLI_GOOGLE_CLIENT_IDS` (comma list of accepted `aud`: web + Android
client ids); `PYNAPLI_APPLE_CLIENT_IDS` (Services ID + bundle id); `PYNAPLI_APPLE_TEAM_ID`,
`PYNAPLI_APPLE_KEY_ID`, `PYNAPLI_APPLE_PRIVATE_KEY` (the .p8 PEM text, secret manager only);
`PYNAPLI_APPLE_REDIRECT_URIS` (`servicesId=https://...`, the redirect_uri a web code exchange must
repeat); `PYNAPLI_SOCIAL_TOKEN_KEY` (seals Apple refresh tokens; strong and distinct, required in
staging/production when the flag is on). Test-only overrides, refused in staging/production:
`PYNAPLI_GOOGLE_JWKS_URL`, `PYNAPLI_APPLE_JWKS_URL`, `PYNAPLI_APPLE_TOKEN_URL`, `PYNAPLI_APPLE_REVOKE_URL`.
Google is on when the flag is on and a client id is set; Apple only when the client ids AND the team
id, key id and key are all set (deletion must be able to revoke).

**Endpoints**

- `GET /v1/auth/social/config` (public) → `SocialSignInConfigDto {google, apple}`. Show a button only
  when its flag is true.
- `POST /v1/auth/social/nonce` (public; any body, e.g. `{deviceId?}`, is accepted and ignored;
  `AUTH_SOCIAL_NONCE_IP` 120/h per IP) →
  `SocialNonceDto {nonce, expiresInSeconds: 600}`. Single use; only its hash is stored (Redis). 404
  `SOCIAL_SIGN_IN_UNAVAILABLE` when no provider is on.
  - **Google**: pass the nonce as is (Credential Manager `setNonce`, GIS `nonce`).
  - **Apple**: pass `lowercase hex SHA-256(nonce)` to Apple (iOS `ASAuthorizationAppleIDRequest.nonce`,
    Sign in with Apple JS `nonce`); the token's `nonce` claim is then that hash. The raw value is also
    accepted. Always send the raw nonce to Pynapli.
- `POST /v1/auth/social/{google|apple}` (public; `AUTH_SOCIAL_IP` 100/h per IP, `AUTH_SOCIAL_SIGN_IN`
  30/h per provider identity) with `SocialSignInRequestDto {idToken, nonce, authorizationCode?,
  birthdate?, confirmedAdult, acceptedTerms, acceptedPrivacy, deviceId?, platform?, appVersion?}`. The
  age-gate fields are exactly email sign-up's (`EmailSignupRequestDto`). There is no `displayName`: the
  provider's name is never used (the Profile step sets one). Answers, in this order:
  1. Provider off or unknown → `404 SOCIAL_SIGN_IN_UNAVAILABLE`.
  2. Token fails any check (signature/JWKS, `iss`, `aud` not exactly one configured client id, `exp`
     passed or missing, `iat` > 5 min ahead, no `sub`, `nonce` claim ≠ the nonce) or the nonce was
     never issued / expired / already spent → `401 INVALID_SOCIAL_TOKEN`. Provider keys unreachable,
     or the nonce store down → `503 SOCIAL_SIGN_IN_TEMPORARILY_UNAVAILABLE`.
  3. **From here the nonce is spent, whatever the answer.** Every retry needs a fresh nonce AND a fresh
     ID token (and, for Apple, the fresh authorization code that comes with it).
  4. Known identity → `200 AuthSessionDto` (same as email sign-in); a suspended/banned/paused account
     → `403 ACCOUNT_NOT_ACTIVE` (appeal below).
  5. Unknown identity whose **provider-verified** address already belongs to an account →
     `409 SOCIAL_EMAIL_HAS_ACCOUNT` ("sign in the way you usually do, then add Google/Apple in
     Settings"). Checked before the age gate. Never linked automatically.
  6. Unknown identity, `birthdate` null/blank → `422 SOCIAL_SIGNUP_NEEDS_AGE_GATE`; nothing created.
     Client: run Birthday → Policies, then a fresh nonce + fresh provider sign-in, and send again with
     the fields.
  7. Unknown identity with the fields → `validateSignupAgeGate` exactly as email sign-up
     (`400 AGE_RESTRICTED`, `BIRTHDATE_REQUIRED`, `INVALID_BIRTHDATE`, `ADULT_CONFIRMATION_REQUIRED`,
     `TERMS_ACCEPTANCE_REQUIRED`, `PRIVACY_ACCEPTANCE_REQUIRED`), then the account is created and
     `200 AuthSessionDto` (no email code). Apple: send `authorizationCode` so deletion can revoke.
- `GET /v1/auth/identities` (bearer) → `LinkedIdentitiesDto {identities: [{provider: email|google|apple,
  linkedAt, emailHint?}], hasPassword}`. `emailHint` is masked (`j•••@gmail.com`).
- `POST /v1/auth/identities/{google|apple}` (bearer; `SOCIAL_IDENTITY_CHANGE` 20/h per account) with
  `LinkSocialIdentityRequestDto {idToken, nonce, authorizationCode?}` → `200 LinkedIdentitiesDto`
  (also when it was already linked to this account). `409 SOCIAL_IDENTITY_IN_USE` (the identity signs
  in to another account), `409 SOCIAL_PROVIDER_ALREADY_LINKED` (this account already has a different
  Google/Apple identity), plus the token errors above, except that a bad/expired/wrong-nonce provider
  token answers **`400 INVALID_SOCIAL_TOKEN`** here (not 401): a 401 on a signed-in route makes the
  client refresh and replay, which would only resend a spent nonce. A 401 on this route always means
  the bearer session.
- `DELETE /v1/auth/identities/{google|apple}` (bearer; same limit) → `200 UnlinkedIdentityDto
  {unlinked: true}`; `409 LAST_SIGN_IN_METHOD`; `404 SOCIAL_IDENTITY_NOT_LINKED`. Works while the
  provider is switched off. Unlinking Apple revokes its grant.
- `POST /v1/auth/account-appeal/social/{google|apple}` (public; `ACCOUNT_APPEAL_IP`) with
  `SocialAccountAppealRequestDto {idToken, nonce, reason}` → `AppealDto`, the social twin of
  `/v1/auth/account-appeal`: `409 ACCOUNT_NOT_RESTRICTED` for an active account, `404
  SOCIAL_ACCOUNT_NOT_FOUND` when the proven identity has no account, plus the token errors.
- Email sign-up is unchanged: an address held by a Google/Apple account gets the same 202 and the
  neutral "already has an account" notice email, never a code.
- Account deletion revokes stored Apple grants (best-effort, after commit) and scrubs every identity;
  the data export lists `signInMethods` (provider, linked_at, masked hint, email_verified,
  last_used_at), never subjects or tokens.

### Browse a city (`POST /v1/location/browse`, G3-C)

- Body `SetTravelLocationRequestDto` (any point; G3-F: typically a place search result nudged on the
  map), any plan → `BrowseLocationDto {browseToken, city, region?, country?, expiresAt}`. The point is
  snapped to its 0.01-degree cell and labelled from the directory ("Near <place>" when no place is
  within ~5 km). The same snapping and labelling apply to `POST /v1/location/travel` and
  `/v1/location/travel/trips`; `TravelLocationDto` echoes the cell centre. Errors: `RISK_RESTRICTED`,
  `AGE_VERIFICATION_REQUIRED`, `TRAVEL_REGION_UNAVAILABLE` (403), `INVALID_TRAVEL_*` (400),
  `TRAVEL_BROWSE_LIMITED` (429, 12 a day). Writes nothing.
- `browseToken` (optional) on `GridQueryRequestDto` (query and count), `SwipeDeckRequestDto` and
  `SwipeActionRequestDto`; a stale or foreign token is `400 INVALID_BROWSE_TOKEN`.
- `403 DESTINATION_SELECT_REQUIRED` from conversation create, Sparks, album requests and swipe likes
  on Free and Social when the target is beyond the actor's real reach (SWIPE_IMPLEMENTATION_SPEC
  "Browse a city"), at home or in a browse (one code; S2-2 made its message place-neutral and the apps
  say which). Past 30 far attempts an hour the far target answers `429 RATE_LIMITED`; a target within
  reach is never refused by that cap (S2-2). Only ties the actor can see exempt a target (a thread in
  their inbox, a match, a profile link, an announced trip); a view, Spark, like or album request
  received never does. A swipe like or Pineapple Like toward a far person whose like on the actor is
  live is accepted only with the match it makes, in the same response (reach-tie fix 2026-12-02).

### Place search (`POST /v1/places/search`, `POST /v1/places/resolve`, G3-F)

- Authenticated, any plan. Body `PlaceSearchRequestDto {query, sessionToken?}` (JSON, never a query string: typed venues stay out of request logs) → `PlaceSuggestionsDto {items: [PlaceSuggestionDto
  {placeId, primaryText, secondaryText?, place?: TravelPlaceDto}], attribution?}`. `query` under 2
  characters answers an empty list without counting; over 80 is `400 INVALID_TRAVEL_SEARCH_QUERY`.
  `sessionToken` is optional; when sent it must be a canonical UUID (`400 INVALID_PLACES_SESSION`); the
  client sends a fresh random one per search and drops it after a pick. `place` (when present) is
  already snapped to its cell; show `attribution` with the results.
- `resolve` with body `PlaceResolveRequestDto {placeId, sessionToken?}` → `TravelPlaceDto` (snapped, city-level labels) for a suggestion that
  came without `place`. `400 INVALID_PLACE_ID`, `404 PLACE_NOT_FOUND`, `403 TRAVEL_REGION_UNAVAILABLE`.
- Both: `429 RATE_LIMITED` (`PLACES_SEARCH` 600/h and 2000/day; `PLACES_RESOLVE` 120/day). Backed by
  `PlaceSearchProvider` (today the GeoNames directory); a different provider changes nothing here.

### Playing Tonight map (`POST /v1/tonight/feed/query`, `GET /v1/tonight/feed`, T1)

- SEC-5: the feed spends `TONIGHT_FEED_QUERY` (720/hour, `429 RATE_LIMITED`) before any other work, and
  the Swipe deck `SWIPE_DECK_QUERY` (720/hour). Radius membership of a session whose owner hides distance
  is judged from their 0.05-degree block, so radius steps can't bracket them.
- No new route: the feed response `TonightFeedResponseDto {items, bubbles}` gains `bubbles:
  [TonightMapBubbleDto {bubbleKey, latitude, longitude, count, thumbnails: [{url, cacheKey?}] (max 3),
  sessionIds, placeLabel?}]`, and each `TonightFeedItemDto` a `bubbleKey?`. Both default to empty/null,
  so older clients ignore them.
- `bubbleKey` is `z:{x}_{y}` (a 0.02-degree zone; the point is the zone CENTRE, `(2n + 0.5)` hundredths
  of a degree) or `c:{latE2}_{lonE2}` (a "Just my city" place: a directory city's point, `placeLabel` its
  name, or a 0.05-degree fallback cell with no label). Never anything finer. A bubble's sessions are
  exactly the `items` with that `bubbleKey`; `sum(count)` equals the number of rows that have one.
  Rows whose owner hides distance have `bubbleKey = null` and `zoneKey = null` (list only). A city
  session's `zoneKey` is the city point's zone.
- Bubbles are grouped after every feed rule and filter, so the map's filters are the request's
  (`intent`, `filters.orientations/lifestyleTags/boundaryItems`, lifestyle needs age verification:
  `403 AGE_VERIFICATION_REQUIRED`). No viewport parameter: the area is always the viewer's own radius
  around their effective location, so a client cannot scan arbitrary places.
- Starting a session: `ProposeTonightSessionRequestDto.locationPrecision` `"zone"` (default) | `"city"`,
  echoed on `TonightSessionDto.locationPrecision`; anything else is `400 INVALID_TONIGHT_PRECISION`.

### Playing Tonight T2: looking for, plan later, verified only (V139)

- `ProposeTonightSessionRequestDto` gains `startsAt?` (ISO-8601 instant; null or within the next
  minute = now, up to 12 hours ahead, else `400 INVALID_TONIGHT_START_TIME`; a few minutes in the past
  reads as now), `lookingFor: [kind]` (`couple | single_woman | single_man | single_other`, empty =
  anyone; anything else `400 INVALID_TONIGHT_LOOKING_FOR`) and `verifiedOnly` (default false; the owner
  must be photo-verified, else `403 TONIGHT_PHOTO_VERIFICATION_REQUIRED`). `TonightSessionDto` echoes
  `startsAt`, `lookingFor` and `verifiedOnly`, and `status` gains `scheduled` (approved, goes live at
  `startsAt`; the window counts from it). `DELETE /v1/tonight/sessions/{id}` and quick exit cancel a
  scheduled session; it counts against the free weekly cap when created, even if cancelled.
- Feed: `TonightFeedQueryRequestDto.showEveryone` (default false = "Matches you"; `GET` takes
  `?showEveryone=true`). Matches you keeps sessions whose `lookingFor` is empty or contains the
  viewer's kind and, when the viewer's own live or scheduled session has a `lookingFor`, only owners of
  those kinds. Kinds are always server-derived (`TonightMemberKinds` in `:shared`), never sent by a
  client about itself. Verified-only sessions reach only photo-verified viewers in both modes (row,
  bubble, Grid `tonightActive` and the Grid "Playing tonight" filter), with no hint otherwise.
- `TonightFeedResponseDto` gains `viewerPhotoVerified` and `everyoneWouldShowMore` (true only when
  Matches you is empty and Everyone would list someone). `TonightFeedItemDto.startsAt?` is set on a
  session planned for later: list only (`bubbleKey` and `zoneKey` null), after the live rows.

### Tonight venues (`POST /v1/tonight/venues/*`, T4a)

Written 2026-11-30, not yet built or run. Public business data only: no member data, no check-ins,
counts or rosters (T4b/T4c). Bearer-authed, any plan; JSON bodies only, so nothing lands in URLs or logs.

- `POST /v1/tonight/venues/nearby` body `TonightVenueNearbyRequestDto {radiusMeters?}` (default 25 km;
  snapped up to a Grid radius step, then capped at 50 km) → `TonightVenueNearbyResponseDto {items:
  [TonightVenueDto {venueId, name, kind, cityName?, distanceLabel?, distanceBucketMeters?}],
  radiusMeters, attribution}` (`distanceLabel` is metric; format `distanceBucketMeters` for the
  viewer's unit). Only
  `active` venues. The distance is the coarse public bucket, cell to cell from the viewer's own
  discovery cell (the Travel point while travelling); neither the viewer's nor the venue's coordinates
  are returned. No location → empty list. Show `attribution` ("© OpenStreetMap contributors (ODbL)")
  with the list. `kind`: `swinger_club | lifestyle_bar | sauna_club | nightclub | party_venue`.
- `POST /v1/tonight/venues/suggest` body `SuggestTonightVenueRequestDto {name (2..80), cityPlaceId,
  kind, website?, osmUrl?, note? (<=200)}` → `SuggestTonightVenueResponseDto {suggestionId, status:
  "pending"}`. `cityPlaceId` is a `/v1/places/search` id; the server resolves the city label. Decoded
  strictly: any other field (coordinates included) is `400 INVALID_TONIGHT_VENUE_SUGGESTION`, as are a
  `nightclub` kind, an unknown city id, a non-http(s) website, a website on a map service (Google
  Maps, goo.gl/maps, maps.app.goo.gl, OpenStreetMap, osm.org, Apple Maps, Bing Maps, Waze, any
  `maps.*` host), a typed coordinate pair (two decimals with 3+ places) in the name, website or note,
  and an `osmUrl` that is not `https://www.openstreetmap.org/{node|way|relation}/<id>`. Compatibility
  rule: because unknown fields are refused, a new optional field ships on the server before any client
  sends it. A failing place lookup is a server error, never this 400.
- `POST /v1/tonight/venues/report-closed` body `{venueId}` → `{received: true}`, the same for a repeat.
  `404 TONIGHT_VENUE_NOT_FOUND` for an unknown or non-active venue. One report per member per venue; the
  third distinct report flags the venue for an admin (it stays listed).

### Tonight venue check-in (T4b)

Written 2026-11-30, not yet built or run. Bearer-authed, free for photo-verified members, JSON bodies only
(no venue id in any URL). Rules: PLAYING_TONIGHT_SPEC "T4b venue check-in".

- `POST /v1/me/tonight/check-in` body `TonightCheckInRequestDto {venueId, delay: "15" | "30"}` →
  `CurrentTonightSessionDto`, whose `session.checkIn` is `TonightCheckInDto {venueId, venueName,
  venueCityName?, status: pending_partner | live, visibleFrom, hardExpiresAt, shareVenueWithPartner,
  needsYourApproval}`. `checkIn` is sent ONLY to the session's own participants (this route, the other
  check-in routes and `GET /v1/me/tonight/session`). Errors: `403 TONIGHT_CHECK_IN_VERIFICATION_REQUIRED`,
  `403 RISK_RESTRICTED`, `409 TONIGHT_CHECK_IN_UNAVAILABLE` (incognito), `409
  TONIGHT_CHECK_IN_LOCATION_STALE` (no own location reported in the last 10 minutes, or the public
  location has not caught up yet / Travel is on: try again in a few minutes), `409
  TONIGHT_CHECK_IN_NO_LIVE_SESSION`, `409 TONIGHT_CHECK_IN_ALREADY_ACTIVE`, `400 TONIGHT_VENUE_TOO_FAR`,
  `400 INVALID_TONIGHT_CHECK_IN_DELAY`, `404 TONIGHT_VENUE_NOT_FOUND`, `429 TONIGHT_CHECK_IN_COOLDOWN` (within 30 minutes of the last check-in), `429 RATE_LIMITED` (6 a day).
- `POST /v1/me/tonight/check-out` (no body) → `CurrentTonightSessionDto`; idempotent, never limited.
- `POST /v1/me/tonight/check-in/approve` and `/decline` (the partner of a together session) →
  `CurrentTonightSessionDto`; `404 TONIGHT_CHECK_IN_NOT_FOUND` when nothing waits for them. Approve has
  the check-in gates.
- `PATCH /v1/me/tonight/check-in` body `UpdateTonightCheckInRequestDto {shareVenueWithPartner}` →
  `CurrentTonightSessionDto` (no change without a check-in).
- `POST /v1/tonight/venues/here` body `TonightVenueRosterRequestDto {venueId}` → `TonightFeedResponseDto`
  with `bubbles = []` and every row's `distanceLabel`, `distanceMeters`, `zoneKey` and `bubbleKey` null.
  The same empty body for anyone not checked in (live, past their own delay, within 3 km) at that venue,
  and for any malformed or unknown body. `429 RATE_LIMITED` at 60/h.
- `TonightVenueDto` (nearby) gains `crowd?`: `"3+" | "10+" | "25+"`, photo-verified viewers only, never
  below 3, and the same for every viewer (no viewer exclusions or match feed into it); held per venue
  for a jittered 10-20 minutes; none for incognito or restricted viewers.
- Clients holding a check-in report their location at least every 5 minutes, moved or not.
- Checking in sets the session's `locationPrecision` to `city` for the rest of the session and never
  changes `verifiedOnly`. Every session within 3 km of an active venue is city-placed in the feed.
- Push kinds `tonight_check_in_proposed`, `tonight_check_in_declined` (partner only, payload `{target:
  "tonight"}`, no venue).
- `429 RATE_LIMITED`: nearby 120/h (fails open on a limiter outage), suggest 5/day and report-closed
  10/day (fail closed), plus at most 5 suggestions still pending under the account per 24 h. Bodies are
  validated before a unit is spent.

### Profile gender (`PATCH /v1/me/profile`, S2-4c, 2026-12-03)

Shipped #266. Rules: PROFILE_SETTINGS_SPEC (gender, change lock).

- `gender` is one of `man`, `woman`, `trans_man`, `trans_woman`, `non_binary` (trimmed, lowercased).
  Anything else, `self_describe` included, is `400 INVALID_GENDER`. Absent (null) = unchanged. `""`
  (clear) is `400 INVALID_GENDER` once a valid gender is stored; with none stored it stays none. A
  partial write that omits `gender` never rewrites the stored one. `genderDetail` is gone from
  `ProfileDto`, `PublicProfileDto` and `UpdateProfileRequestDto` (an old client's value is ignored).
- Change lock: a write that sets a gender with none stored is free. With one stored, a different
  gender is the member's one in-app change (recorded as `editor`); after that, any different gender is
  `409 GENDER_CHANGE_LOCKED` ("Your gender can't be changed again in the app. Contact support to
  change it.") and nothing in the request is written. The same gender is not a change. Concurrent
  writes are serialised on the profile row, so only one can use the change.
- Birthdate lock (SEC-1, same row lock): a first birthdate and the stored one re-sent are free. After
  age verification any other birthdate is `409 BIRTHDATE_LOCKED`; before it, one change per 30 days,
  else `409 BIRTHDATE_CHANGE_COOLDOWN`. Nothing in a refused request is written.
- A real change (editor here, or support below; never a first set) also, in the same transaction:
  retires the member's unanswered outgoing likes and Pineapple Likes (no match and no live like back:
  `swipe_actions.retired_reason = 'gender_changed'`, V152; no Pineapple refund), so they leave the
  targets' Likes You (the Activity rows are hidden; an undelivered side effect is dropped), and ends
  the member's proposed, scheduled or active Playing Tonight sessions (and only those sessions' venue
  check-ins), and cancels their live Psync sessions (whose likes are then never delivered). The
  response is unchanged; no WebSocket event is sent (clients refetch over HTTP as usual).
- Restored gender (deletion fingerprint, founder decision 2026-12-03): an account created by email
  sign-up or Google / Apple sign-up (or a first Google / Apple link to an account with no gender yet)
  whose address or provider subject matches a deleted account's unexpired gender lock fingerprint
  starts with that gender, recorded as source `restored` (V153); `GET /v1/me` then answers that gender
  with `genderChangeAvailable: false`. An address also matches through its canonical form (`+tag` and
  Gmail-dot aliases, V155). Silent by design: no member-facing response or field says where the gender
  came from (the data export labels the row "Set by Pynapli"; only the admin lookup shows `restored`).
  Fingerprints and the canonical address hash are never returned by any endpoint.
- `UpdateProfileRequestDto.genderSource: String?` (`onboarding` or `gate`): a history label for a first
  set only; it never decides whether a write is free (an unknown or absent value on a first set is
  recorded as `gate`).
- `ProfileDto.genderChangeAvailable: Boolean` (default true): own profile (`GET /v1/me`, the profile
  update response) only; false once the one change is used. Never on `PublicProfileDto` or any other
  member's payload.
- Filters: a `self_describe` value in `genders` / `partnerGenders` (Grid, Swipe, Psync, saved filters)
  is dropped silently; other unknown keys are still `400`.

### Grid (`POST /v1/grid/query`)

- Cards stay minimal (id, name, thumbnail, online, distance label, linked-partner mini, `verified`,
  `coupleVerified`). `coupleVerified` is server-computed: true only while the person and the partner in
  the mini are both photo-verified, so it is false whenever the mini is hidden. Profile detail
  (`PublicProfileDto`) carries the same `coupleVerified`.
- `verifiedCouplesOnly` (Grid query and Swipe deck request, default false) returns only people whose
  card would carry `coupleVerified` for this viewer. It does not set or change `linkedOnly`.
- Partner filters (G2-3; Grid query, Swipe deck request and Psync filters; all optional, old clients
  omit them): `partnerGenders: [String]` and `partnerOrientations: [String]` (structured
  ProfileTaxonomies keys, self-describe rejected, at most 8), `partnerMinimumAge` /
  `partnerMaximumAge: Int?` (18..99, min <= max), `partnerVerifiedOnly: Boolean`, and
  `excludeSingleMen: Boolean` ("No single men"). Invalid values return `INVALID_GRID_FILTER` /
  `INVALID_SWIPE_FILTER` / `INVALID_SAVED_FILTER_PAYLOAD`. Each is tested only against the linked
  partner this viewer is shown (the `linkedOnly` gate), so a hidden partner never matches; any
  partner filter implies Linked without setting `linkedOnly`. Free, and never relaxed on Swipe.
- `LinkedPartnerMiniDto.age: Int?` and `gender: String?` (G2-3): the partner's own declared display
  age and gender key, set only on a mini the server shows this viewer: Grid cards, the public
  profile's partner preview, Swipe and Psync cards (2026-12-01), and on the Tonight feed only for an
  active linked partner the owner shows publicly.
- Blocks, privacy and risk apply before cards are returned.
- Tier volume caps (page size and depth) are enforced server-side. **Cursor tokens carry scope and
  seen-count state**, so a client can't bypass tier depth by changing the requested limit. Grid
  cursors are sealed (AES-GCM, opaque to the client) and pages are at least 12 cards.
- `radiusMeters` is snapped up to 2, 5, 10, 25, 50 or 100 km; distances, order and radius
  membership are computed between coarse location cells (see GRID_IMPLEMENTATION_SPEC "Location
  privacy"). `distanceMeters`/`distanceLabel` are null when the person hides distance.
  `resultLimitReached` is true when a capped tier hit its depth and more candidates exist behind the
  paid gate.
- Open messaging from the Grid is allowed when the recipient's settings and risk policy allow.
- `haventChattedOnly: Boolean` (G2-4, Grid only, default false): leaves out people the viewer exchanged a
  direct message with in the last 24 hours (FILTERS_SPEC "Presence").
- `POST /v1/grid/count` (G2-4) was removed 2026-12-04 (founder rule: the Grid never shows a count of
  people). It now answers 404; older clients' filter sheets treat that as no count and say "Apply".

#### Section 2 contract (plan G2–G12, 2026-11-24)

Every field below is additive with a default, so older clients still parse (`PynapliJson` ignores
unknown keys) and older requests mean what they meant.

- `GridCardDto.fresh: Boolean = false`: the "New" marker. Server rule: the account is under 72 hours
  old or added an approved public photo in the last 24 hours, **and** was active in the last 24 hours.
- `GridCardDto.activeAgo: String? = null`: a coarse server-computed key, never a timestamp. One of
  `online`, `15m`, `1h`, `3h`, `today`, `week`; each covers the window up to its bound after the
  previous one (`15m` ≤ 15 min, `1h` ≤ 1 h, `3h` ≤ 3 h, `today` ≤ 24 h, `week` ≤ 7 days). `online`
  always agrees with `online = true`. Null when older than 7 days, never seen, or the member hides their
  activity (incognito; such members' online dot follows today's rules). Clients should treat an unknown
  key as null. Since the dot holds 15 minutes after the last activity, the first key after it is
  normally `1h`. Favorites cards carry both fields too.
- `GridQueryRequestDto.freshOnly: Boolean = false`: the Fresh quick chip; only cards whose `fresh`
  would be true. Free. It replaces "Recently joined": `recentlyJoinedOnly = true` (older clients, saved
  filters) is read as `freshOnly = true`. Send `freshOnly` from now on.
- Sparse areas: a first page that would show fewer than 12 people is answered from the 100 km step
  instead, and **pages normally**: send the returned `nextCursor` with the same request (same
  `radiusMeters` as before; the cursor carries the widened scope).
  `GridQueryResponseDto.widened: Boolean = false` is true on that page and on every page continuing its
  cursor, so the client can say "Showing people farther away".
- Order: boosted, then everyone else, then demoted (no activity in 30 days, or no approved photo), each
  by distance. Online is a filter, never an order.
- Grid messaging reason: `PublicProfileDto.messagingUnavailableReason: String? = null` (profile detail,
  `GET /v1/profiles/{userId}`, where `allowGridMessages` already lives). `"VERIFY_TO_MESSAGE"` exactly when
  `allowGridMessages` is false because the owner takes Grid messages from photo-verified members only and
  the viewer is not verified: link to photo verification. Null in every other case, including the owner's
  matches-only, no-one or off settings; blocks and hides never get a reason (the profile is simply not
  found). The send path is unchanged: a refused Grid open is still `403 MESSAGING_NOT_ALLOWED`.
- Presence: see "Realtime" (`POST /v1/presence/heartbeat`).

#### Section 3 contract (paywall on tap, 2026-11-25)

Additive and defaulted, like Section 2. Rules: GRID_IMPLEMENTATION_SPEC "Locked cards past the tier
depth".

- `GridQueryRequestDto.acceptLockedCards: Boolean = false`. Send `true` only from a client that
  renders locked cards as paywall tiles. Without it nothing changes: the Grid stops at the tier depth
  with `resultLimitReached = true` and no `nextCursor`. A cursor from an opted-in request is
  `INVALID_GRID_CURSOR` on a request without the flag, and the other way round.
- With it, paging continues past the depth: Free positions 60–599 (0-based) and Social 600–1199
  come back locked; Select is never locked. `resultLimitReached` then means the end of the locked
  window (more people exist behind it), with `resultLimitTier` the viewer's tier.
- `GridQueryResponseDto.lockedFromIndex: Int? = null`: the 0-based position in the whole result
  where locking starts (60 for Free, 600 for Social). Set on the page holding the first locked card,
  on every later page, and on an unlocked page whose next page starts locked. Null otherwise and
  always null without the opt-in.
- `GridQueryResponseDto.unlockTier: String? = null`: the plan that unlocks them, `"social"` (Free)
  or `"select"` (Social); set whenever `lockedFromIndex` is.
- `GridCardDto.locked: Boolean = false`. A locked card has no identity:
  - `userId` and `rankToken`: the same opaque token, `"locked_"` + 22 base64url characters, stable
    for this viewer and this member, different for every other viewer. Use it as a list key only. It
    is never a user id: every route that takes one (profile detail, favourites, block, hide, report,
    Spark, album request, private album, message, Swipe like and like-back, partner-link invite)
    refuses it with that route's usual malformed-id answer (400 or 404), and the presence stream
    ignores it.
  - `displayName = ""`; `linkedPartner`, `activeAgo`, `visitingFrom`, `visitingUntil` are null.
  - Kept: `thumbnailUrl` (the approved thumbnail, same URL rules), `online`, `distanceLabel` and
    `distanceMeters` (null when the member hides distance), `visiting`, `tonightActive`, `verified`,
    `coupleVerified`, `fresh`.
  - Tapping a locked card opens the paywall; the client must never fetch a profile for it.
- Locked pages are rate-limited more tightly: see SECURITY_ROUTE_MATRIX (`GRID_LOCKED_PAGE`, 180 an
  hour since G3-D, `429 RATE_LIMITED`). The locked window has no end (G3-D): paging continues until
  the ranked people run out.
- The plan text said the targeted routes answer `ENTITLEMENT_REQUIRED` for a locked card. They don't:
  a locked card carries no id to send, so the routes answer as for any malformed id. That way the
  refusal does not tell the caller that the token belongs to a real, locked member.

### Swipe

- Match creation is server-authoritative. Dealbreakers are hard; soft filters expand only when
  allowed.
- `actionId` is a client-generated idempotency key. A reused `actionId` with a different
  target/action/note is rejected. **Idempotent retries never spend Pineapple Like inventory twice.**
- `noteText` is only valid on `pineapple_like` (trimmed, 1-140 characters, else
  `PINEAPPLE_LIKE_NOTE_TOO_LONG`); the `intro_note` action is retired (`INVALID_SWIPE_ACTION`). When
  the recipient turned notes off the request fails `PINEAPPLE_LIKE_NOTE_NOT_ACCEPTED` (409) with
  nothing spent; the same Pineapple Like without the note succeeds. `ActivityEventDto.noteText`
  carries the note on the recipient's `pineapple_like` item. The Play product
  `pynapli_intro_notes_3` is no longer in the catalog; `POST /v1/store/play-store/purchases/one-time`
  still accepts it and credits 3 Pineapple Likes.
- Rewind is entitlement-gated, soft-rewinds the latest eligible Like/Pass, and returns a fresh deck
  session and card token for the restored card; `rewound=false` when nothing can be safely restored.
  S2-1 (2026-12-01): only the single most recent decision, under 24 h,
  never Psync-delivered; otherwise `rewound=false` with `code = "NOTHING_TO_REWIND"` (new optional
  field on `SwipeRewindResponseDto`, null from older servers).
- S2-1 stale decks: a card token is accepted for 24 h after its deck was dealt (the deck session and
  its cursor still end after 30 minutes, `400 STALE_SWIPE_DECK_SESSION`); past 24 h the action is
  `400 STALE_SWIPE_DECK_SESSION`. Clients re-deal and keep their queue (SWIPE_IMPLEMENTATION_SPEC
  "Stale deck sessions").
- S2-1 review: a swipe on a card that already has a swipe recorded (a second device raced this one) is
  `409 SWIPE_CARD_ALREADY_USED`; clients treat it as already saved and drop their copy quietly.
- `POST /v1/swipe/unmatch` (S2-1) body `UnmatchRequestDto { targetUserId, conversationId: String? = null }`
  → `UnmatchResponseDto { unmatched: true }`; idempotent (a repeat, or the other side first, is still
  `true`); `404 MATCH_NOT_FOUND` without a match (or a malformed id); `429 RATE_LIMITED` past 60 an hour.
  Silent for the other person: pushes still queued between the two are skipped. In a group conversation
  both are in, one of them leaves it (MESSAGING_SPEC "Unmatch"). P-8: `conversationId` is the open
  conversation; when it is a Psync couple group the caller is in and `targetUserId` is their counterpart
  there, the target ends both matches at once (the group is gone) and a partner ends only their own. Any
  other id, a malformed one, or none is the per-pair unmatch. Afterwards `POST /v1/activity/flirts` and
  `POST /v1/activity/album-requests` between the pair answer `FLIRT_NOT_ALLOWED` /
  `ALBUM_REQUEST_NOT_ALLOWED`, as for a block. Rules: SWIPE_IMPLEMENTATION_SPEC "Unmatch".
- `GET /v1/profiles/{userId}?source=swipe` (S2-1): the open came from Swipe, so no Viewed Me row is
  recorded, honoured only for someone dealt to the viewer in the last 24 hours (or the linked partner
  whose mini was on such a card, `swipe_deck_cards.shown_partner_user_id`, V144); any other value or
  none records the view as before.
- P-3b, liking back a couple (PSYNC_SPEC "Liking back a couple (P-3b)"). All fields are additive and
  optional; older clients and servers ignore them.
  - `POST /v1/swipe/like-back` body `LikeBackRequestDto { targetUserId, pairSessionId: String? = null }`.
    With `pairSessionId` (the card's `ActivityEventDto.pairSessionId`) one call answers a "liked you
    together" card as the couple: `targetUserId` is the card's person and must be one of that session's
    two participants, the caller neither. A malformed, unknown or foreign session, or a session whose
    likes went to someone else, answers `409 LIKE_BACK_NOT_AVAILABLE` (the same as any like that isn't
    there). Free: one like for the card, and none when no answerable partner is new. Without
    `pairSessionId` it is the individual like-back as before (R2 may match the other partner too).
  - `SwipeActionResponseDto.pairMatch: MatchDto? = null`: the second match the call made or found. For a
    couple's card `match` is the card's person when matched and `pairMatch` the other partner; for a
    Swipe like or an individual like-back it is the other partner matched by R2. Null when only one
    person matched: the client names exactly who matched.
  - `ActivityEventDto` (Likes You, `GET /v1/activity`), on `swipe_like` / `pineapple_like` items only:
    `pairSessionId: String? = null` (set with `pairUserId` on a folded couple card; send it back as
    above), `likeBackAvailable: Boolean? = null` (the like can be answered now by the shared answerable
    rule and is not yet matched; for a couple card, either like can be; null from older servers: offer
    it), and `matched: Boolean = false` (already answered by a match). A couple card is one row of the
    page and of the Free / Social reveal; `nextCursor` may carry the ids of folded partner events past
    its anchor, so paging never repeats or skips a row.
  - `PublicProfileDto.likeBackAvailable: Boolean = false` (`GET /v1/profiles/{userId}`): this person's
    like on the viewer can be answered now and the viewer's Likes You reveals it; the profile's Like back
    is an individual `POST /v1/swipe/like-back`.
  - Deploy: ship the server before clients. An older server ignores `pairSessionId` and answers only the
    card's person, so a new client's couple answer would match one partner.
- S2-2 reach honesty (2026-12-02): `SwipeDeckResponseDto.contactReachMeters`
  (Int?, the Grid's value: how far a Free or Social viewer may like without a tie, max(100 km, home
  sparse radius), 100 km in Travel mode; null on Select, on Psync decks and from older servers) and
  `SwipeCardDto.beyondReach` (Boolean, default false: a "needs Select" hint. The like rule's distance,
  but counting only ties the viewer can already see: a conversation in their inbox, a match, a profile
  link, an announced trip; never "they liked, viewed or flirted with me", the paid Likes You). So a like
  on a marked card may still be accepted, and then always with `match` set (the person liked the
  viewer: "try it, match if mutual"). The rewound card carries `beyondReach` too. Clients send the
  like anyway (founder decision 2026-12-02, "try it, match if mutual"); on `DESTINATION_SELECT_REQUIRED`
  (or `RATE_LIMITED` from the far-attempt cap) they show the Select upsell and don't resend a like for
  that card in that deck. Pass is always free.
- S2-3 ranking (2026-12-02): `SwipeCardDto.outsideYourFilters` (Boolean,
  default false, so older servers and the rewound card send false): the deck ran thin and this card was
  dealt by a relaxation step, so the person is outside at least one of the viewer's soft filters
  (SWIPE_IMPLEMENTATION_SPEC "Default Deck / Never-Empty"). Clients show a small "Outside your
  filters" tag. No other field changes: a person mixed into the deck because they liked the viewer
  carries nothing that says so.
- S2-3b Pineapple Like placement (2026-12-02): `SwipeCardDto.pineappleLike`
  (Boolean, default false) and `SwipeCardDto.pineappleNote` (String?, default null, at most 140
  characters). True when this person holds a live Pineapple Like on the viewer (not rewound; a Travel
  one only while its trip is active or within 24 h after) and the card is on the viewer's own filters
  (never on a relaxed card, never on a Psync deck). The server deals the newest such cards first, at
  most three a page; clients show a Pineapple badge ("Sent you a Pineapple Like") and the note. The note
  is null without one and never sent without the flag. Ordinary likes set nothing. Older clients ignore
  both fields. The rewound card (`SwipeRewindResponseDto.card`) sends false and null: a Pineapple card
  the viewer passes and rewinds comes back unbadged (it is badged again on a later deck).
- S2-4a mutual match (2026-12-03; shipped #265): `SwipeDeckRequestDto.showEveryone`
  (Boolean, default false = "Matches you": only people who fit the viewer's "Looking for" and are looking
  for someone like the viewer; true = "Everyone"). Part of the deck scope, so a cursor from the other mode
  is refused like any changed filter; ignored on Psync decks (always "Everyone").
  `SwipeDeckResponseDto.everyoneWouldShowMore` (Boolean, default false): this was a solo "Matches you"
  first page with no cards and "Everyone" would deal at least one; clients offer "Show everyone".
  "Who can like me" is enforced on every deck, and a Like or Pineapple Like toward someone who does not
  admit the viewer's kinds answers `INVALID_SWIPE_TARGET` (the same as any ineligible target, whether or
  not that person already likes the viewer; a pass is allowed). A linked viewer counts as a couple to a
  target only when their partner is shown to that target. Answering a like from someone whose rule
  excludes the viewer is only `POST /v1/swipe/like-back` (Likes You), which never reads "Who can like me".
  Rewind never brings back a card the deck would not deal. Older clients send no
  `showEveryone` and get "Matches you"; members who set neither field see no change.
  Own-profile fields: `ProfileDto.lookingFor` / `UpdateProfileRequestDto.lookingFor` and
  `DiscoverySettingsDto.likesFrom` / `UpdateDiscoverySettingsRequestDto.likesFrom` (lists of
  `couple`, `single_woman`, `single_man`, `single_other`; empty = anyone; on update null = unchanged,
  empty = anyone; stored trimmed, lowercased, de-duplicated and sorted; anything else is
  `INVALID_LOOKING_FOR` / `INVALID_LIKES_FROM`). Neither is on `PublicProfileDto`, `SwipeCardDto` or any
  other member's payload. Rules: SWIPE_IMPLEMENTATION_SPEC "Mutual match (S2-4a)".
- `GET /v1/matches` was removed. Matches reach users through conversations.

### Psync

Rules: [PSYNC_SPEC.md](PSYNC_SPEC.md). Code: `psync/PsyncSessionRoutes.kt`, `psync/PsyncStreamRoutes.kt`,
DTOs in `shared/network/dto/PsyncDtos.kt`, client `shared/network/PsyncApi.kt`. All routes are bearer-authed.
A session id that is not a UUID or unknown answers `404 PSYNC_SESSION_NOT_FOUND`. A non-participant gets the
same 404 on the session read, deck, actions, recap and nudge, and `403 PSYNC_NOT_PARTICIPANT` on the setup and
lifecycle steps. A step the session's status does not
allow answers `409 PSYNC_INVALID_STATE`. Status codes: `psyncStatusFor` (`plugins/StatusPageStatusCodes.kt`);
any code it does not list answers 400.

| Method and path | Request | Response | Errors beyond the three above |
|---|---|---|---|
| `POST /v1/psync/sessions` | `CreatePsyncSessionRequestDto { filters: SwipeDeckRequestDto, deckSize = 25 }` (empty body: defaults) | `PsyncSessionDto` | `RISK_RESTRICTED` 403, `INVALID_PSYNC_DECK_SIZE` 400 (1..50), `INVALID_PSYNC_FILTER` 400, `AGE_VERIFICATION_REQUIRED` 403 (lifestyle tags, caller), `PSYNC_NO_LINKED_PARTNER` 400, `PSYNC_DECK_SIZE_NOT_ALLOWED` 403, `PSYNC_TRAVEL_NOT_ALLOWED` 403, `PSYNC_DISTANCE_NOT_ALLOWED` 403, `PSYNC_SESSION_LIMIT_REACHED` 403, `PSYNC_SESSION_ALREADY_ACTIVE` 409, `PSYNC_PARTNER_AGE_VERIFICATION_REQUIRED` 403 |
| `POST /v1/psync/sessions/{id}/accept` | none | `PsyncSessionDto` | `RISK_RESTRICTED` 403 |
| `POST /v1/psync/sessions/{id}/deny` | none | `PsyncSessionDto` (`cancelled`) | refused once the deck is dealt (`PSYNC_INVALID_STATE`) |
| `POST /v1/psync/sessions/{id}/suggest-filters` | `SuggestPsyncFiltersRequestDto { filters, deckSize: Int? = null }` (missing body: `PSYNC_INVALID_STATE`) | `PsyncSessionDto` (`configuring`, approvals and Start taps reset) | `INVALID_PSYNC_FILTER`, `AGE_VERIFICATION_REQUIRED`, `PSYNC_PARTNER_AGE_VERIFICATION_REQUIRED`, `INVALID_PSYNC_DECK_SIZE`, `PSYNC_DECK_SIZE_NOT_ALLOWED`, `PSYNC_DISTANCE_NOT_ALLOWED` (plan checks only for a participant) |
| `POST /v1/psync/sessions/{id}/start` | none | `PsyncSessionDto` (`ready` with the caller's `started`, or `active` once both tapped) | `PSYNC_DECK_EMPTY` 409, `PSYNC_LOCATION_CHANGED` 409, `PSYNC_DISTANCE_NOT_ALLOWED` 403 (reach shrank since both agreed), `RATE_LIMITED` 429 (empty-deal retries, 12 an hour), `PSYNC_INVALID_STATE` (a lapsed invite: closed out as `expired`) |
| `POST /v1/psync/sessions/{id}/leave` | none | `PsyncSessionDto` (`cancelled` before the deal, `completed` after) | none |
| `GET /v1/psync/sessions/{id}/deck` | none | `PsyncDeckResponseDto { sessionId, deckSize, cards: [PsyncDeckCardDto { card: SwipeCardDto, cardToken, viewerAction, bothLiked }] }` | `PSYNC_INVALID_STATE` (not active or paused) |
| `POST /v1/psync/sessions/{id}/actions` | `SubmitPsyncActionRequestDto { cardToken, action: like \| pass \| pineapple_like }` (missing body: `PSYNC_INVALID_CARD`) | `PsyncActionResponseDto { recorded, actedCount, deckSize, sessionCompleted, bothLiked }` | `PSYNC_INVALID_ACTION` 400, `RISK_RESTRICTED` 403, `RATE_LIMITED` 429 (`SWIPE_ACTION`), `PSYNC_INVALID_CARD` 404 (bad token or dropped card), `PINEAPPLE_LIKE_INVENTORY_REQUIRED` 403, `PSYNC_INVALID_STATE` (paused, ended or past the deadline) |
| `POST /v1/psync/sessions/{id}/pause` | none | `PsyncSessionDto` (`paused`) | none |
| `POST /v1/psync/sessions/{id}/resume` | none | `PsyncSessionDto` (`active`) | none |
| `POST /v1/psync/sessions/{id}/complete` | none | `PsyncRecapDto` (ends the session for both) | none |
| `GET /v1/psync/sessions/{id}/recap` | none | `PsyncRecapDto` | `PSYNC_INVALID_STATE` (not completed) |
| `POST /v1/psync/sessions/{id}/nudge` | none | `PsyncNudgeResponseDto { sent }` | `PSYNC_NUDGE_COOLDOWN` 429 (one a minute) |
| `GET /v1/psync/sessions/{id}` | none | `PsyncSessionDto` | none |
| `GET /v1/me/psync/session` | none | `CurrentPsyncSessionDto { session: PsyncSessionDto?, maxDeckSize: Int? }` | none |

Fields worth knowing:

- `PsyncSessionDto`: `status` (`invited | configuring | ready | active | paused | completed | expired |
  cancelled`), `participants[]` (`PsyncParticipantDto { role, consentStatus, approved, started }`),
  `locationLabel` (the Travel destination, or null for home), `deckEmpty` (P-2: both tapped Start and nobody
  matched; back to `ready`), and before the deal only `maxDeckSize` (P-2) and `maxRadiusMeters` (P-4): the
  couple's plan caps, null when not known (offer everything; the server still checks). `deckSize` is the
  dealt count after the deal, minus dropped cards.
- `PsyncDeckCardDto.viewerAction` and `bothLiked` are the caller's own: never the partner's decision.
- `PsyncActionResponseDto.recorded = false`: an earlier decision on the card stands; refetch the deck.
- `PsyncRecapDto`: `profilesReviewed`, `bothLikedCount`, `togetherMatchCount` (never shrinks),
  `togetherMatches[]` (re-filtered per viewer on every read), `soloMatchCount` / `partnerSoloMatchCount`
  (sessions resolved before P-3 only), `filtersSummary`, `startedAt`, `endedAt`. P-8:
  `PsyncMatchDto.conversationId: String? = null` on each together match: the couple's group with that
  target when the viewer is an active member of it (open by id); null otherwise and from older servers.
- P-8, Psync couple group (MESSAGING_SPEC "Psync couple group"): a together match opens one conversation
  `kind = "group"`, `origin = "psync"` (a new origin value, never accepted from a client). It is listed and carries `newMatch` / `matchedUserId` like a matched 1:1 (for the
  target, `matchedUserId` names one partner still in the group and matched, and `unmatchEndsPsyncMatch`
  says Unmatch with the group's id ends both). The
  group id is also on `MatchDto.conversationId` (the `match` and `pairMatch` of `SwipeActionResponseDto`
  from `POST /v1/swipe/actions` and `POST /v1/swipe/like-back`), `MatchCelebrationDto.conversationId`
  (`GET /v1/matches/celebrations`) and the Activity match row's `ActivityEventDto.conversationId`, each
  only for an active member of a live group; all optional, null from older servers, where clients fall
  back to get-or-create the 1:1.
- Realtime: `/v1/psync/stream` sends `PsyncRealtimeDeltaDto { sessionId, type, occurredAt }`, types
  `session_updated`, `partner_started`, `session_active`, `partner_finished`, `session_completed`,
  `session_paused`, `session_resumed`, `nudge`, `both_liked` (`PsyncBroadcaster`). No swipe detail; refetch
  over HTTP.

Liking back a couple (P-3b), on Swipe and Activity routes (details under Swipe above):

- `POST /v1/swipe/like-back` `LikeBackRequestDto { targetUserId, pairSessionId: String? }` returns
  `SwipeActionResponseDto { match, pairMatch, likesRemaining }`; `409 LIKE_BACK_NOT_AVAILABLE`, `409 OUT_OF_LIKES`.
  A `pairSessionId` whose pair is no longer shown to the caller answers as an individual like-back (P-5 L9a).
- `ActivityEventDto` likes carry `pairUserId`, `pairSessionId`, `likeBackAvailable`, `matched`; `nextCursor`
  may carry `consumedEventIds` (folded partners past the anchor); an older replica answers
  `INVALID_ACTIVITY_CURSOR`.
- `PublicProfileDto.likeBackAvailable`.

### Activity

- Tabs: `all`, `views`, `flirts` (taps, swipe likes, Pineapple Likes, notes), `matches`, `requests`
  (album access, partner/Psync/Tonight invites). No client has a Matches tab (new matches live in the
  Messages rail); `matches` stays valid for older clients only.
- Cursors are signed and viewer/tab-scoped. The reveal (Free 1, Social 10, Select all) is worked out on
  every page from the tab's newest rows, so it stays the same across pages (AC-2).
- The reveal applies to `flirts` and `views`, and to the like, flirt and view rows of `all`. `requests`
  and `matches` are never gated on any plan: `hasGated` false and `revealLimit` null. A dismissed row keeps
  its place in the reveal, so dismissing never reveals the next person (ACTIVITY_SPEC "What the reveal
  cap applies to").
- `hasGated` (AC-7): more Likes You / Viewed Me rows wait behind the reveal. A flag, never a count; set on
  the tab's last page (`all`: its first). `gatedCount` stays on the wire for installed clients and is
  always the same flag as 0 or 1; current clients read `hasGated || gatedCount > 0`.
- Push data for Activity opens a tab (`target`, `activityTab`, `activityEventType`) and carries no event id;
  clients have no row focus (AC-7, A25).
- The summary applies the same visibility/block/risk filters as the feed. `badgeCount` counts the
  unseen rows of one list, `ActivityBadgeRules.BADGE_EVENT_TYPES` in `:shared`: flirts, likes
  (`swipe_like`, `pineapple_like`, `intro_note`), pending album requests, partner chat invites, open
  Psync invites (invitee has not answered, session not lapsed) and album grants. It excludes profile
  views (`profileViewCount` is separate) and matches (no Activity tab shows them; `matchCount` is kept
  for installed clients and is always `0`). `latestBadgeOccurredAt` follows the same set. If the
  recipient disables Viewed lists, view rows disappear from their feed and count.
- Capped counts: when the plan caps the reveal (`fullActivityReveal` false) the summary sets
  `countsCapped: true` and clamps: an unseen flirt or like inside the Flirts reveal window counts, and
  every gated one together adds exactly 1 (to `flirtCount`/`likeCount`, and once to `badgeCount`);
  `profileViewCount` is at most the reveal limit plus 1. Clients show the Activity badge and the Likes
  You heart as a dot, never a number, when `countsCapped`. Uncapped plans get exact counts and
  `countsCapped: false`.
- Requests pill and opening tab (AC-8, A15, 2026-12-10; additive, defaults for older servers):
  `psyncInviteCount` (open Psync invites) and `albumGrantedCount` (unseen album grants), the two badge types
  that had no field (Requests is never gated, so plain counts); `latestBadgeTab: String?`, `"flirts"` or
  `"requests"`, the client tab holding the newest unseen badge row (`"flirts"` on a tie, null when nothing is
  unseen). A tab name, never a time or a count. Clients draw a dot (never a number) on the Flirts pill from
  `flirtCount + likeCount`, on Requests from the four Requests counts, never on Views, and open Activity from
  the nav on `latestBadgeTab`.
- `ActivityEventDto.actorOnline: Boolean = false` (AC-8, A21): the actor is online now through the Grid's
  presence gate (online in Redis and Grid-visible, not incognito, not hidden while travelling, not
  quarantined). Set only on the rows a page serves, which are already past blocks, "hide from people you
  know", risk and the reveal; fails closed (false) on any presence error. Never a time or a place.
- `GET /v1/activity` first page (no cursor) carries `seenThrough`: the server's database clock, read
  before the page is read (never a stored row's time, so it says nothing about who acted; later pages
  send null). A row stamped after it stays unseen when it is echoed back.
- `POST /v1/activity/seen` (AC-2 badges, 2026-12-10) has two forms on one route:
  - **Tab watermark** `{tab, through}`: `through` is the feed's `seenThrough`. Marks every row of the
    tab's types (`flirts` also clears pre-V92 `intro_note`; `all` clears every type) that occurred at
    or before `through`, clamped to now, seen, gated rows included. Responds `{markedCount: 0}` always:
    no ids and no count, so a capped plan never learns how many gated rows it cleared. A malformed or
    missing `through` is `400 INVALID_ACTIVITY_SEEN_THROUGH`; an unknown tab `400 INVALID_ACTIVITY_TAB`.
  - **Ids** `{eventIds}` (older clients, max 100): marks those rows; a couple card's lead id also marks
    the folded partner event. `markedCount` counts only the ids sent.
- `POST /v1/activity/{eventId}/dismiss` on a couple card's lead id also removes the folded partner
  event (same recipient, actor = the lead's pair user, same `pairSessionId`).
- Album-request respond and dismiss only act on the recipient's own rows.
- Match and partner-invite CTAs use server-provided ids (`matchId`, `conversationId`); **clients never
  invent a conversation from an Activity row.**
- `/v1/activity/stream` sends `ActivityDeltaDto` invalidation hints for the authenticated recipient
  only. Clients refetch after a delta (the selected tab only when the delta is for it, then the
  summary) and refetch both on reconnect. A background refresh marks the tab seen only while Activity
  is the uncovered front surface of a visible app (ACTIVITY_SPEC "Badge and seen rules"). After a tab
  or id seen, a dismiss or an album-request answer, the server sends the member's own sockets a
  content-free delta `{type: "seen", tab: "all"}` (no `eventId`, no count;
  `ActivityBadgeRules.SEEN_DELTA_TYPE`): clients refetch only the summary, never banner on it, and never
  mark seen in response.
- Activity is not Messages.

#### Push payloads (anonymous actor kinds)

A push's FCM data map is `notificationId`, `recipientUserId`, `kind`, `platform`, `createdAt`, `payload`,
plus `subjectId` and `actorUserId` where the kind allows. For `like`, `pineapple_like`, `flirt`,
`profile_view` and `album_request` (`NotificationKind.ANONYMOUS_ACTOR_KINDS`; the last three since
AC-1, 2026-12-09), neither `actorUserId` nor `subjectId` is sent. The `payload` JSON is only
`{target: "activity", activityTab, activityEventType, detailLevel}`, with no `viewerUserId`,
`actorUserId` or `requesterUserId`. Who liked, flirted or viewed is a paid reveal. The actor is kept
only on the server's notification row (throttle, contact hide). The client opens the Activity tab, and
the feed decides what is revealed.

#### Push message shape per platform (AC-6, 2026-12-10)

No FCM message has a top-level `notification` block.

- **Android:** data-only, `android.priority = high` for every kind, `android.collapse_key` = kind, except a
  `message`, which is non-collapsible (MC-5, M21: FCM keeps at most four collapse keys per device; the app posts it
  under the tray tag `message:<conversationId>`, so one chat keeps one entry and opening it clears it). A `message`
  push also has `android.ttl` = 4 hours (MC-5): FCM drops every stored non-collapsible push past 100 for an offline
  device, so stale message pushes expire first; other kinds keep FCM's default TTL. The
  data map above plus `title` and `body` (the privacy-safe copy from the notification row), which
  `PynapliFirebaseMessagingService` draws. There is no `android.data`, because it would replace the
  top-level map.
- **iOS:** the copy is in `apns.payload.aps.alert {title, body}`, with `sound`, `mutable-content`,
  `category` = kind, `apns-priority` 10/5 by urgency and `apns-collapse-id` = kind (a `message`:
  `message:<conversationId>`, MC-5 M21, so pushes from two chats no longer replace each other). The data map has no
  `title`/`body`.

The anonymous-kind rules above apply on both platforms (`FcmMessageBuilderTest`).

### Messages

- Swipe-originated chat requires a match; a Pineapple Like note shows on the like in Activity and never
  opens a chat. Grid chat follows recipient settings and risk policy.
- **Origins (MC-7, 2026-12-17).** `ConversationDto.origin` is `grid`, `swipe` or `psync` (a P-8 couple group,
  server-made). `CreateDirectConversationRequestDto.origin` (`POST /v1/messages/threads`, default `grid`)
  accepts `grid` and `swipe` only; anything else, including the retired `intro_note` and `psync`, is
  `400 INVALID_CONVERSATION_ORIGIN`. A partner invite has no origin of its own: the chat it grows keeps its
  origin. Clients treat `origin` as an open string and render an unknown value as a plain row.
- `DiscoverySettingsDto.gridMessagePolicy` is one of `everyone`, `verified_only` (sender
  photo-verified), `matches_only`, `no_one`; `PATCH /v1/me/discovery-settings` rejects anything else
  with `INVALID_GRID_MESSAGE_POLICY`. A refused Grid open is `403 MESSAGING_NOT_ALLOWED` for every
  option. `PublicProfileDto.allowGridMessages` is computed for the viewer under the same rule, and
  `PublicProfileDto.messagingUnavailableReason` says `"VERIFY_TO_MESSAGE"` when only the viewer's
  missing photo verification stands in the way (see Grid, "Section 2 contract").
- Risk policy can hold outbound first messages for review.
- Partner invite requires an active link plus partner **and** third-party consent.
  `ConversationDto.partnerInvite` is present while unresolved, with each side's consent status.
- Several invites can be open in one conversation (added 2026-11-19). `ConversationDto.partnerInvites`
  (list, empty from older servers) carries every open invite the viewer is party to; `partnerInvite`
  stays for older clients as the one the viewer answers first. `POST .../partner-invite/accept` and
  `.../decline` take an optional `?inviteId=` naming the invite a third party answers. Without it the
  server acts on the caller's own open invite, treats a repeat after the caller's own invite was
  resolved as an idempotent accept (a decline is refused), and otherwise acts only when exactly one
  open invite awaits the caller's approval. An invited person naming another invite, an id from another
  conversation, or an ambiguous id-less call gets `PARTNER_INVITE_NOT_FOUND`. An invite that would make
  someone active next to a person they are blocked with gets `MESSAGING_NOT_ALLOWED`. An invited
  (not yet active) viewer's `participants` hold only the active participants and themselves, with
  `invitedByUserId` only on their own row; their `partnerInvites` hold only their own invite. An
  invitee's `partnerStatus` goes back to `pending` when someone else joins or an active person leaves.
  Re-inviting within 24 hours of a decline by either side is `PARTNER_INVITE_COOLDOWN`;
  `ConversationDto.ownPartnerInviteCoolingDown` (read mark only, null elsewhere and from older servers)
  says so for the viewer's own partner so clients hide the manual Invite button.
- `ConversationDto.partnerOffers` (added 2026-11-18, optional; sent on
  `POST /v1/messages/threads/{id}/read` only, which every client open and refresh ends with; null
  elsewhere and from older servers) is the per-viewer "Bring your partner" offer on a matched
  conversation: `bringPartner { partnerUserId, partnerDisplayName }` is the viewer's own linked partner,
  acted on with the existing `POST .../partner-invite` (same accepts, nothing new); `participantPartners
  [{ participantUserId, partnerDisplayName }]` names another participant's linked partner the viewer is
  already allowed to see, display only. Another open invite does not hide it. Absent once that partner
  has had any invite to the thread and on any block among the would-be participants (P-8 dropped the
  old "later of a Psync together match's two conversations" rule). Rules: [MESSAGING_SPEC.md](MESSAGING_SPEC.md) "Partner
  Invite Flow".
- `ConversationDto.newMatch` (Boolean, added 2026-11-18) is the server's per-viewer answer to "does
  this conversation belong in my new-matches rail". Clients render it and never infer it; `null` only
  comes from an older server, where clients fall back to `origin == "swipe" && lastMessage == null`.
  `POST /v1/messages/threads/{id}/read` (opening the thread) clears a match on a thread with history
  for the opener; any message that becomes visible in the thread clears it for both, for good. Rules:
  [MESSAGING_SPEC.md](MESSAGING_SPEC.md) "New-matches rail".
- `ConversationDto.matchedUserId` (String, S2-1 2026-12-01): the
  viewer's match counterpart in this direct conversation, the person "Unmatch" ends the match with.
  Null without a match and from older servers (clients then offer no Unmatch). In a Psync couple group
  (P-8) it names a counterpart who is still an active participant and still matched with the viewer.
- `ConversationDto.unmatchEndsPsyncMatch` (Boolean, default `false`, P-8): per viewer; true for the
  target of a Psync couple group while both partners are still in it, where "Unmatch" (sent with this
  conversation's `conversationId`) ends the match with BOTH partners and closes the group for everyone.
  Clients then ask "Unmatch this couple?" and offer no combined "Unmatch and report" (reports of one
  person go through the message / profile report). False everywhere else and from older servers.
- "Met in person" (added 2026-11-19; routes moved 2026-11-24 so no id is in a path): `POST
  /v1/met-in-person/offers` (`{ threadId }`) returns
  `MetInPersonOffersDto { offers }`, the viewer's own actions, one `MetInPersonOfferDto` per other
  participant they can confirm (`canConfirm`, with `partner` when they may tick that person's partner) or
  take back (`canWithdraw`, within 30 days). Clients ask for it when the conversation menu opens, never on
  open or refresh; it is not on the read mark, so it can never break opening a conversation. It depends
  only on facts the viewer already knows (not their risk tier). `POST /v1/met-in-person/confirmations`
  (`{ threadId, subjectUserId, includePartner, action: "confirm" | "withdraw" }`) answers with the
  caller's own state for that person, never a count or anyone else's confirmation; a take-back answer
  carries no name (`subjectDisplayName` is empty: clients keep the one they showed). Every refusal,
  including a malformed body, an unknown action and nothing to take back, is `MET_IN_PERSON_NOT_AVAILABLE`
  (403); a repeat confirm changes nothing; giving again after a withdrawal waits 180 days. The
  conversation, the person and the action are never in the path, because request logs record paths.
  Both routes share the per-user `met_in_person` rate limit (240 an hour). Nothing is notified. `PublicProfileDto.metInPerson` and
  `metInPersonAsCouple` are batch-computed booleans shown only with the person's opt-in
  (`DiscoverySettingsDto.showMetInPersonBadge`, default false). Rules:
  [TRUST_AND_SAFETY_SPEC.md](TRUST_AND_SAFETY_SPEC.md) "Met in person".
- Typing (`{ isTyping }`) is Select-only and silently no-ops without entitlement.
- **Read receipts are server-masked:** a Social/Select sender sees `read` only when every active
  recipient is Social/Select eligible; Free viewers get `sent`.
- **View-once photos (MC-VO, 2026-12-14).** `SendMediaMessageRequestDto.viewOnce` (default false; a
  view-once photo carries no caption, else `400 VIEW_ONCE_NO_CAPTION`). `MessageDto.viewOnce` and
  `viewOnceOpened` (viewer-relative: a recipient opened it; for the sender, every eligible recipient did). A
  view-once photo never has a `mediaUrl`, for anyone, the sender included. `POST
  /v1/messages/{messageId}/view-once/open` returns the image bytes (`Cache-Control: no-store`), once per
  recipient, with a 30-second recovery re-serve; then `410 VIEW_ONCE_ALREADY_OPENED`. Not view-once,
  deleted, the caller's own, not an eligible participant or gone: `404 VIEW_ONCE_NOT_AVAILABLE`; `429
  RATE_LIMITED` past 120 opens an hour. `POST /v1/messages/{messageId}/reveal` refuses a view-once photo
  (`404 VIEW_ONCE_NOT_AVAILABLE`). Rules: [MESSAGING_SPEC.md](MESSAGING_SPEC.md) "View-Once Photos".
- **Disappearing timers are removed (MC-VO).** `PUT /v1/messages/threads/{threadId}/expiry` is gone (404),
  and no DTO carries a message or conversation expiry any more. Stamped legacy rows drain server-side.
- **`MessageDto.clientIdempotencyKey` (MC-6) is the sender's own:** a message carries the key its send
  used only when the viewer is its sender (send and replay answers, thread pages, the inbox
  `lastMessage`); for everyone else it is null. A client matches it against its unconfirmed sends, so a
  send whose answer was lost resolves to the delivered message instead of a "Not sent" bubble.
- `/v1/messages/stream` emits recipient-scoped deltas. Create/delete/read/conversation-update deltas
  trigger an HTTP refetch; typing deltas are short-lived hints (`MessageDeltaDto.expiresAt` is still sent,
  but clients time the indicator on their own clock, MC-5 M25). They carry ids, never a message body or key.
- Cursor, status/deliveryStatus and composer rules: [MESSAGING_SPEC.md](MESSAGING_SPEC.md).

### Media and private albums

Signed URLs are short-lived. Linked-partner access is never automatic. Revoking access is free and
immediate.

### Partner links

Either user can unlink. A link never grants control of the other account, its media or its chats,
and partner-link APIs never mutate another user's settings. The subscription benefit is computed
separately.

- `POST /v1/profile-links/invitations` (SEC-5): the target must be someone the requester could start
  contact with (within reach or a visible tie; Select exempt), else the neutral `403 LINK_INVITE_NOT_AVAILABLE`.
  `429 PROFILE_LINK_PENDING_LIMIT` at 3 pending outgoing invites (incoming ones never count);
  `429 RATE_LIMITED` past 10 invites sent a day; both are checked before anything about the target. An
  invite unanswered for 7 days has expired: gone from both summaries, can't be accepted or declined
  (`PROFILE_LINK_INVITE_NOT_FOUND`), holds no slot, and either person may invite again. The invite push is unchanged.
- Display names (SEC-5 review): LRM/RLM/ALM are stripped; other invisible or line-breaking characters are
  `400 DISPLAY_NAME_INVALID_CHARACTERS`.

### Subscriptions

- Never trust client premium flags; the linked-partner benefit is server-computed.
- `GET /v1/subscriptions/inventory` returns the tier catalog, product catalog and the user's balances.
  SUB-0 (2026-12-18): it also carries `ownSubscription` (`OwnSubscriptionDto?`, default null, additive):
  the caller's own Google Play / App Store subscription that hasn't ended, `{ tier, state }` with
  `state` one of `active`, `payment_issue` (grace period or account hold), `pending` (pending
  payment, paused, or not verified yet). Expired, revoked and refunded subscriptions are never
  returned; active/grace count only inside their period, pending ones whatever their dates (Google
  puts a held plan's expiry in the past) until untouched for 100 days. It is present even when the
  plan grants nothing right now or a linked partner's plan covers the caller, so a client never offers
  a second, parallel checkout; it carries no ids, tokens or dates. Play ON_HOLD and PAUSED purchases
  are stored as `pending` (grants nothing, re-checked by the sync on its normal stale cadence), a cancelled pending purchase as
  `expired`.
- `POST /v1/subscriptions/dev/purchases` is local/dev only: `403 DEV_STORE_PURCHASES_DISABLED` unless
  `PYNAPLI_DEV_STORE_PURCHASES_ENABLED=true` (off by default even locally since SEC-4; production-like
  startup refuses the flag), then `404` for anything but a direct loopback request (no proxy or tunnel
  header, like the dev sign-up shortcuts), then bearer auth.
- App Store validation and restore are not built (iOS).

### Safety, reports, appeals

Safety check-in (T3, TRUST_AND_SAFETY_SPEC "Safety check-in"), bearer-authed, never gated, in-app
only (nothing is sent outside the app):

- `GET /v1/me/safety` -> `SafetyOverviewDto {share?, hasLinkedPartner, watching[]}`: the caller's own
  night and any night their linked partner shared with them (`WatchedSafetyShareDto` carries
  `areaLabel` only when the member shared their area: "Within about 2 km of ..." or "In <city>").
- `POST /v1/me/safety/share` `StartSafetyShareRequestDto {checkInMinutes 15..240, nickname?, shareArea,
  tonightSessionId?}` -> `SafetyShareDto`. Without a linked partner the night is a personal timer
  (`partnerIncluded = false`; `nickname` and `shareArea` are ignored; only the member is pushed).
  Errors: `INVALID_SAFETY_NAME`, `INVALID_SAFETY_CHECK_IN_TIME`, `SAFETY_PROFILE_REQUIRED` (400);
  `SAFETY_SHARE_ALREADY_ACTIVE` (409); `RATE_LIMITED` (429).
- `POST /v1/me/safety/share/check-in` `{nextCheckInMinutes?}` -> `SafetyShareDto` ("I'm OK").
- `DELETE /v1/me/safety/share` -> `SafetyOverviewDto` (end the night; idempotent).
- `SafetyShareDto.status` is `ok | due | overdue`, computed at read time; `alertAt` = due + 10 min;
  `alertCovered` is false in a night's last minutes, when a missed check-in can no longer alert the
  partner before the 12 h end. The member's own DTO never carries a location.
- `POST /v1/me/tonight/quick-exit` -> `CurrentTonightSessionDto {session: null}`: ends the caller's
  current Playing Tonight session (live, proposed or scheduled) at once; idempotent.

- Block, report, hide, appeals and support contact are **never premium**.
- Blocks apply across Grid, Swipe, Activity and Messages. Hiding removes a profile from the viewer's
  discovery without treating it as blocked.
- `GET /v1/blocks` and `GET /v1/hidden-profiles` are cursor-paged (SEC-5): `?cursor=` (the previous
  page's `nextCursor`) and `?limit=` (clamped 1..100, default 50), newest first; `nextCursor` is null on
  the last page (defaulted, so older clients read the first page). A malformed cursor is `400 INVALID_CURSOR`.
- A `message` report needs `targetId` = a message the reported person sent into a conversation the
  reporter belongs to (left or not); anything else answers `REPORT_TARGET_NOT_FOUND`. The text is
  copied into the report (`evidence_text`) so moderators see it even after deletion.
- Report history is reporter-scoped and user-safe (status, category, target type, display name,
  timestamps); never moderator notes, risk state, admin reasons or private reported-user data.
- Appeal history is owner-scoped (status, user reason, optional admin note, target, timestamps). One
  open appeal per target.
- A suspended or banned account appeals through `POST /v1/auth/account-appeal` with email and password
  (rate-limited like login). **The password is checked before account status**, there and at sign-in,
  so a wrong password never reveals that an account exists or is suspended. Sign-in answers
  `ACCOUNT_NOT_ACTIVE` for such accounts; an active account gets `ACCOUNT_NOT_RESTRICTED` (409). An
  account that signs in with Google or Apple appeals through `POST
  /v1/auth/account-appeal/social/{provider}` with a fresh provider sign-in (Section 5 contract).

### Age verification

- Market requirements are server-controlled. Raw provider data never reaches clients; user endpoints
  return status, method, provider, timestamps and user-safe messages.
- `POST /v1/verification/start` requires `confirmedAdult=true`, an adult DOB on the profile and a
  supported method.
- The provider callback and admin review are not client surfaces; they need provider/admin
  authorization and a review reason.
- `GET /v1/verification/requirements` has no client caller and is frozen.

### Photo verification

- `GET /v1/verification/photo` returns `PhotoVerificationStatusDto` (`none`, `challenge` with the pose,
  `pending`, `verified`, `rejected` with `rejectionReason` and `retryAvailableAt`).
- `POST /v1/verification/photo/challenge` issues a random server pose valid 10 minutes (10/hour;
  `PHOTO_VERIFICATION_PENDING` / `_ALREADY_VERIFIED` 409, `_COOLDOWN` 429).
- `POST /v1/verification/photo/uploads` returns a signed upload slot for the selfie; the client PUTs the
  bytes there, then `POST /v1/verification/photo/submit` with `challengeId` + `mediaAssetId` (5/day).
  A failed submit is not retried blindly: refetch the status (a lost response leaves it pending).
- The selfie URL is never returned to the client after upload; only admin reviewers get a signed URL.
- RT-5 D1: `/v1/verification/couple` (`GET`, `POST /challenge`, `POST /uploads`, `POST /submit`) is the
  joint couple selfie, with the same DTOs and limits, for either partner of an active link. The status is
  the pair's (the same on both accounts). `COUPLE_VERIFICATION_NOT_LINKED` (409) without an active link,
  or when the link ended before approval.

### Realtime

Streams: `/v1/presence/stream`, `/v1/activity/stream`, `/v1/messages/stream`, `/v1/psync/stream`.
WebSockets are never the sole authority; clients refetch canonical state on reconnect. Don't stream
full grid reorders or a partner's individual Psync swipes. Auth rules:
[BACKEND_ARCHITECTURE_SPEC.md](BACKEND_ARCHITECTURE_SPEC.md#realtime).

Presence subscribe frame (client to server): `PresenceStreamSubscribeDto { userIds, surface? }`. Each
frame replaces the socket's watch. `surface` missing (or `"grid"`) watches with the Grid's eligibility,
at most 200 ids; `"swipe"` (S2-7) with the Swipe deck's (`swipe_visible`), at most 12 ids, and live only
for ids dealt to the viewer in the last 24 hours and not unmatched (a card's owner or the partner shown
on it; S2-7 reviews), or on the viewer's own live Psync deck (`PsyncPresenceWatchLookup`, PSYNC_SPEC "Deck rules (P-4)"; read again every 5 minutes on a long-lived socket, and an id that drops out is sent
the ordinary "offline" frame); any other value is ignored. Non-eligible, never-dealt, blocked or hiding ids answer the same
"offline" snapshot frame as anyone offline and get no transitions (SWIPE_IMPLEMENTATION_SPEC "Live
presence on the deck"). Deltas to clients stay `PresenceDeltaDto`; the surfaces a transition is live on
are server-internal. An account may hold 10 presence sockets per replica, at most 5 watching each surface
(counted from a socket's first frame; other streams 5). Deploy the server before clients that send `surface`: an older server ignores the
unknown key and would treat a Swipe watch as a Grid watch.

Presence (plan G2, 2026-11-24; privacy review 2026-11-25): any authenticated HTTP request and a
realtime socket **opening** mark the caller online for 15 minutes; a socket's periodic re-auth does not.
`POST /v1/presence/heartbeat` (re-added; bearer auth, no body, `204` with no body, echoes nobody's
presence) keeps an idle foregrounded app online: call it about every 60 s while in the foreground, never
in the background. Calling it more often does no harm and no extra writes (one write per user a minute).
Logout and account deletion end presence at once. The presence stream sends
`PresenceDeltaDto(online = true)` when a subscribed person comes online and `online = false`, after a
random 0–60 s delay, when they go offline; only for members the Grid could show (never incognito,
Grid-hidden, hidden while travelling, suspended or deleted). A subscribe frame keeps at most the first 200
distinct valid ids. Each subscribe frame is answered with one `PresenceDeltaDto` per id it adds (not
answered on this socket since it last entered): `online = true` only for a member the stream would
broadcast, not blocked either way, not hiding from the viewer and online now; the same `online = false`
frame for everyone else. At most one such snapshot a second per socket (2026-12-01).
`lastActiveAt` is the emission minute. SEC-5 review: on the Grid surface, an id the viewer may not
follow (beyond their reach with no visible tie or favorite) or that is not showable to them is answered
with `known = false` (`online = false`, the same frame whether that member is online or not; a field
older clients ignore and read as offline). Clients keep the card's HTTP state for it. The same follow
scope gates `online`/`lastActive` on `GET /v1/profiles/{id}`, the Favorites list and Activity rows
(no dot, no last-active line outside it); Browse-a-city Grid pages keep their HTTP online flags.
`PUT /v1/favorites/{userId}` refuses a target that isn't showable and followable with `PROFILE_NOT_FOUND`.

### Admin

All admin routes live under `/v1/admin`, require admin auth (roles, MFA) and are audited. They are
never exposed to app clients. Only the moderation queues (reports, review queue, appeals, risk, age
review, photo verification, pending profile photos) are active; the other admin endpoints (dashboard, user lookup, subscription support,
partner-link review, metrics) are frozen. "Met in person" moderation (added 2026-11-19) is new routes
under the same gate, built minimally: one read view and three actions (each with its undo) under
`/v1/admin/met-in-person`, each senior + step-up MFA + `X-Admin-Reason` and audited (TRUST_AND_SAFETY_SPEC "Met in person"). See
[ADMIN_MODERATION_CONSOLE_SPEC.md](ADMIN_MODERATION_CONSOLE_SPEC.md).

Tonight venue review (T4a, 2026-11-30, written, not yet built or run), operator-level (no senior role or
MFA; venues are public business data), every decision with `X-Admin-Reason` and a `tonight_venue.*` /
`tonight_venue_suggestion.*` audit row: `GET /v1/admin/tonight-venues?status=&flagged=true&limit=&after=` (`{items, nextCursor}`; flagged
venues newest flag first, others oldest first; items carry the live values and OSM's latest
`osmName/osmLatitude/osmLongitude` beside them, plus `flaggedAt`),
`POST /v1/admin/tonight-venues/{id}/approve` (body `{confirmedPublicBusiness: true}` required),
`POST /{id}/reject|close|reopen`, `POST /{id}/edit` (name, kind,
latitude+longitude, cityName, countryCode), `GET /v1/admin/tonight-venues/suggestions?status=`,
`POST /suggestions/{id}/approve` (body: latitude, longitude, `confirmedPublicBusiness: true`, optional
name/kind/city: the admin places the venue) and `POST /suggestions/{id}/reject`. Every decision clears
the venue's flags and closure reports; deciding a suggestion drops its author, note, website and OSM
link. Codes:
`404 TONIGHT_VENUE_NOT_FOUND | TONIGHT_VENUE_SUGGESTION_NOT_FOUND`, `409 TONIGHT_VENUE_STATE_CONFLICT |
TONIGHT_VENUE_SUGGESTION_NOT_PENDING`, `400 INVALID_TONIGHT_VENUE | INVALID_TONIGHT_VENUE_STATUS |
TONIGHT_VENUE_PUBLIC_BUSINESS_REQUIRED | INVALID_REVIEW_CURSOR`. OSM-driven moves back to review are
audited as `tonight_venue.osm_changed_review` by `system:tonight-venue-loader`.

Gender support (S2-4c, 2026-12-03, shipped #266), under the user lookup's gate
(registered when an admin token is configured; senior admin + step-up MFA + `X-Admin-Reason`):
`POST /v1/admin/users/{userId}/gender` with `AdminSetGenderRequestDto {gender}` sets a member's gender
past the in-app lock (one of the five, else `400 INVALID_GENDER`; `404 USER_NOT_FOUND`; `400
INVALID_USER_ID`). The member's current gender again writes nothing (no history row, no audit row) and
answers `changed: false`. A change writes, in ONE transaction, a `support` row in
`profile_gender_changes` with the admin id as `changed_by` (it does not give the member a new in-app
change), the `user_gender_set` admin audit row (reason, `from` = the row-locked stored value, `to`), and
the change consequences above (likes retired, Tonight ended). It answers `AdminUserGenderDto {userId,
gender, changed, genderChangeAvailable, genderChanges}`. History sources: `onboarding`, `gate`,
`editor`, `support`, `restored`. `GET /v1/admin/users/{userId}` (`AdminUserLookupDto`) now also
carries `gender`, `genderChangeAvailable` and `genderChanges` (oldest first: `fromGender`, `toGender`,
`source`, `changedBy`, `createdAt`).

## Open items

- [ ] Idempotency is consistent for swipe actions, messages and notifications, but not yet for every
  purchase and mutation.
- [ ] Full API error catalog.

## Do not

- Expose internal risk scores or exact raw location.
- Let Firebase decide product authorization.
- Use offset pagination for live surfaces.
- Trust client premium or subscription state.
- Let partner-link APIs mutate another user's account settings.
