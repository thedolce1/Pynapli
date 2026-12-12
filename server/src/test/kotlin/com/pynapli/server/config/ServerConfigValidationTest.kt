package com.pynapli.server.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerConfigValidationTest {
    @Test
    fun localEnvironmentAllowsDeveloperDefaults() {
        assertEquals(emptyList(), localConfig().startupValidationIssues())
    }

    @Test
    fun stagingEnvironmentRejectsLocalDefaultsAndMissingRuntimeSecrets() {
        val issueCodes = stagingWithLocalDefaults().startupValidationIssues().map { it.code }.toSet()

        assertTrue("DATABASE_URL_NOT_PRODUCTION_SAFE" in issueCodes)
        assertTrue("DATABASE_PASSWORD_NOT_PRODUCTION_SAFE" in issueCodes)
        assertTrue("REDIS_URL_NOT_PRODUCTION_SAFE" in issueCodes)
        assertTrue("REDIS_TLS_REQUIRED" in issueCodes)
        assertTrue("REDIS_AUTH_REQUIRED" in issueCodes)
        assertTrue("APP_CHECK_ENFORCEMENT_REQUIRED" in issueCodes)
        assertTrue("APP_CHECK_PROJECT_NUMBER_REQUIRED" in issueCodes)
        assertTrue("GCS_MEDIA_STORAGE_REQUIRED" in issueCodes)
        assertTrue("MEDIA_BUCKET_NOT_PRODUCTION_SAFE" in issueCodes)
        assertTrue("FIREBASE_PUSH_PROVIDER_REQUIRED" in issueCodes)
        assertTrue("FIREBASE_PROJECT_ID_REQUIRED" in issueCodes)
        assertTrue("ADMIN_API_TOKEN_REQUIRED" in issueCodes)
        assertTrue("RUNTIME_CURSOR_SECRETS_REQUIRED" in issueCodes)
        assertTrue("MET_IN_PERSON_TOKEN_SECRET_REQUIRED" in issueCodes)
        assertTrue("PLAY_STORE_ACCOUNT_ID_KEY_REQUIRED" in issueCodes)
        assertTrue("CONTACT_BLOCK_KEYS_REQUIRED" in issueCodes)
        assertTrue("ADMIN_MFA_ENFORCEMENT_REQUIRED" in issueCodes)
        assertTrue("ADMIN_ROLES_REQUIRED" in issueCodes)
    }

    @Test
    fun productionLikeEnvironmentsRefuseMissingOrSharedContactBlockKeys() {
        val missing =
            validStagingConfig()
                .copy(contactBlockEmailKey = "pynapli-local-dev-contact-block-email-key")
                .startupValidationIssues()
                .map { it.code }
        val shared =
            validStagingConfig()
                .copy(contactBlockTargetKey = "contactblockemailstagingruntimevalue123456789")
                .startupValidationIssues()
                .map { it.code }
        val reusedCursorSecret =
            validStagingConfig(environment = "production")
                .copy(contactBlockTargetKey = "discoverystagingruntimevalue123456789")
                .startupValidationIssues()
                .map { it.code }

        assertEquals(listOf("CONTACT_BLOCK_KEYS_REQUIRED"), missing)
        assertEquals(listOf("CONTACT_BLOCK_KEYS_MUST_DIFFER"), shared)
        assertEquals(listOf("CONTACT_BLOCK_KEYS_MUST_DIFFER"), reusedCursorSecret)
        assertEquals(emptyList(), localConfig().startupValidationIssues())
    }

    @Test
    fun productionLikeEnvironmentsRefuseMissingOrSharedMetInPersonTokenSecret() {
        val missing =
            validStagingConfig()
                .copy(metInPersonTokenSecret = "pynapli-local-dev-met-in-person-token-secret")
                .startupValidationIssues()
                .map { it.code }
        val reusedCursorSecret =
            validStagingConfig(environment = "production")
                .copy(metInPersonTokenSecret = "swipedeckstagingruntimevalue123456789")
                .startupValidationIssues()
                .map { it.code }
        // K3 must also stay distinct from both contact block keys, in either direction.
        val reusedContactBlockEmailKey =
            validStagingConfig()
                .copy(metInPersonTokenSecret = "contactblockemailstagingruntimevalue123456789")
                .startupValidationIssues()
                .map { it.code }
        val contactBlockTargetKeyReusesK3 =
            validStagingConfig(environment = "production")
                .copy(contactBlockTargetKey = "metinpersonstagingruntimevalue123456789")
                .startupValidationIssues()
                .map { it.code }

        assertEquals(listOf("MET_IN_PERSON_TOKEN_SECRET_REQUIRED"), missing)
        assertEquals(listOf("MET_IN_PERSON_TOKEN_SECRET_REQUIRED"), reusedCursorSecret)
        assertEquals(listOf("MET_IN_PERSON_TOKEN_SECRET_REQUIRED"), reusedContactBlockEmailKey)
        assertEquals(listOf("MET_IN_PERSON_TOKEN_SECRET_REQUIRED"), contactBlockTargetKeyReusesK3)
    }

    @Test
    fun stagingEnvironmentAcceptsProductionSafeRuntimeConfig() {
        assertEquals(emptyList(), validStagingConfig().startupValidationIssues())
    }

    @Test
    fun productionEnvironmentRejectsSandboxPlayBilling() {
        val issueCodes =
            validStagingConfig(
                environment = "production",
                playStoreSandboxEnabled = true,
            ).startupValidationIssues().map { it.code }

        assertEquals(listOf("PLAY_STORE_SANDBOX_FORBIDDEN"), issueCodes)
    }

    @Test
    fun productionLikeEnvironmentsRefuseTheDevSignupShortcuts() {
        val staging = validStagingConfig().copy(devSignupShortcutsEnabled = true).startupValidationIssues().map { it.code }
        val production = validStagingConfig(environment = "production").copy(devSignupShortcutsEnabled = true).startupValidationIssues().map { it.code }

        assertEquals(listOf("DEV_SIGNUP_SHORTCUTS_FORBIDDEN"), staging)
        assertEquals(listOf("DEV_SIGNUP_SHORTCUTS_FORBIDDEN"), production)
        assertEquals(emptyList(), localConfig().copy(devSignupShortcutsEnabled = true).startupValidationIssues())
    }

    @Test
    fun socialSignInIsOffByDefaultAndEachProviderNeedsItsWholeConfig() {
        assertFalse(localConfig().googleSignInConfigured())
        assertFalse(localConfig().copy(googleClientIds = listOf("web")).googleSignInConfigured(), "the flag is off")
        assertTrue(localConfig().copy(socialSignInEnabled = true, googleClientIds = listOf("web")).googleSignInConfigured())
        val appleIdsOnly = localConfig().copy(socialSignInEnabled = true, appleClientIds = listOf("com.pynapli.app"))
        assertFalse(appleIdsOnly.appleSignInConfigured(), "no revocation key, no Apple")
        assertTrue(appleIdsOnly.copy(appleTeamId = "T", appleKeyId = "K", applePrivateKeyPem = "pem").appleSignInConfigured())
    }

    @Test
    fun productionLikeEnvironmentsRefuseProviderOverridesPartialAppleAndAWeakSocialTokenKey() {
        val overridden = validStagingConfig().copy(googleJwksUrl = "http://127.0.0.1/jwks").startupValidationIssues().map { it.code }
        assertEquals(listOf("SOCIAL_PROVIDER_ENDPOINT_OVERRIDE_FORBIDDEN"), overridden)

        val partialApple =
            validStagingConfig()
                .copy(socialSignInEnabled = true, appleClientIds = listOf("com.pynapli.app"), socialTokenKey = "socialtokenstagingruntimevalue123456789")
                .startupValidationIssues()
                .map { it.code }
        assertEquals(listOf("APPLE_SIGN_IN_INCOMPLETE"), partialApple)

        val defaultKey = validStagingConfig().copy(socialSignInEnabled = true, googleClientIds = listOf("web")).startupValidationIssues().map { it.code }
        assertEquals(listOf("SOCIAL_TOKEN_KEY_REQUIRED"), defaultKey)

        val sharedKey =
            validStagingConfig()
                .copy(socialSignInEnabled = true, googleClientIds = listOf("web"), socialTokenKey = "contactblockemailstagingruntimevalue123456789")
                .startupValidationIssues()
                .map { it.code }
        assertEquals(listOf("SOCIAL_TOKEN_KEY_REQUIRED"), sharedKey)

        assertEquals(emptyList(), localConfig().copy(socialSignInEnabled = true, googleJwksUrl = "http://127.0.0.1/jwks").startupValidationIssues())
    }

    @Test
    fun appleRedirectUrisParseClientIdEqualsUri() {
        assertEquals(
            mapOf("com.pynapli.web" to "https://app.pynapli.com/auth/apple?x=1"),
            appleRedirectUrisFrom(" com.pynapli.web=https://app.pynapli.com/auth/apple?x=1 , broken, =nope"),
        )
    }

    @Test
    fun incompleteCdnConfigFailsFastInAnyEnvironment() {
        val issueCodes =
            localConfig(mediaDeliveryProvider = "cdn")
                .startupValidationIssues()
                .map { it.code }
                .toSet()

        assertTrue("MEDIA_CDN_BASE_URL_REQUIRED" in issueCodes)
        assertTrue("MEDIA_CDN_KEY_NAME_REQUIRED" in issueCodes)
        assertTrue("MEDIA_CDN_SIGNING_KEY_REQUIRED" in issueCodes)
    }

    @Test
    fun playStoreRtdnRequiresStaticTokenOrOidcConfig() {
        val issueCodes =
            localConfig(playStoreRtdnEnabled = true)
                .startupValidationIssues()
                .map { it.code }

        assertEquals(listOf("PLAY_STORE_RTDN_AUTH_REQUIRED"), issueCodes)
    }

    @Test
    fun productionLikeCorsOriginsMustBeHttpsNonLocalAndExact() {
        val issueCodes =
            validStagingConfig(
                corsAllowedOrigins =
                    listOf(
                        "http://app.pynapli.com",
                        "https://localhost:8081",
                        "https://*.pynapli.com",
                    ),
            ).startupValidationIssues().map { it.code }.toSet()

        assertTrue("CORS_ORIGIN_MUST_BE_HTTPS" in issueCodes)
        assertTrue("CORS_ORIGIN_NOT_PRODUCTION_SAFE" in issueCodes)
        assertTrue("CORS_ORIGIN_WILDCARD_FORBIDDEN" in issueCodes)
    }

    @Test
    fun productionLikeCorsAcceptsRealPwaOrigins() {
        val config =
            validStagingConfig(
                corsAllowedOrigins = listOf("https://app.pynapli.com", "https://staging.pynapli.com:8443"),
            )

        assertEquals(emptyList(), config.startupValidationIssues())
    }

    @Test
    fun anAgeVerificationProviderNeedsItsOwnStrongCallbackSecret() {
        val withProvider = validStagingConfig().copy(ageVerificationProvider = "persona")
        assertEquals(listOf("AGE_VERIFICATION_CALLBACK_SECRET_REQUIRED"), withProvider.startupValidationIssues().map { it.code })
        assertEquals(
            listOf("AGE_VERIFICATION_CALLBACK_SECRET_REQUIRED"),
            withProvider.copy(ageVerificationCallbackSecret = withProvider.adminApiToken).startupValidationIssues().map { it.code },
            "reusing the admin token defeats the point",
        )
        assertEquals(
            emptyList(),
            withProvider.copy(ageVerificationCallbackSecret = "provider-callback-signing-secret-0123456789").startupValidationIssues(),
        )
    }

    @Test
    fun emptyCorsOriginsStayValidForAMobileOnlyDeployment() {
        // CORS gates browser requests only, so a deployment with no web client is legitimate.
        assertEquals(emptyList(), validStagingConfig(corsAllowedOrigins = emptyList()).startupValidationIssues())
    }

    @Test
    fun malformedCorsOriginFailsFastInAnyEnvironment() {
        // configureHTTP silently ignores an entry it cannot split on "://", so without this the web
        // app would just stop working in production with nothing logged.
        val issueCodes =
            localConfig(corsAllowedOrigins = listOf("app.pynapli.com"))
                .startupValidationIssues()
                .map { it.code }

        assertEquals(listOf("CORS_ORIGIN_MALFORMED"), issueCodes)
    }

    @Test
    fun corsOriginWithTrailingPathIsRejected() {
        // allowHost() would receive "app.pynapli.com/" as the host and never match a real Origin.
        val issueCodes =
            localConfig(corsAllowedOrigins = listOf("https://app.pynapli.com/"))
                .startupValidationIssues()
                .map { it.code }

        assertEquals(listOf("CORS_ORIGIN_MALFORMED"), issueCodes)
    }

    @Test
    fun localCorsOriginsMayStayHttpLoopback() {
        // The local default is http://localhost:8081 for the wasm dev server; only production-like
        // environments get the https/non-loopback rules.
        assertEquals(
            emptyList(),
            localConfig(corsAllowedOrigins = listOf("http://localhost:8081")).startupValidationIssues(),
        )
    }

    @Test
    fun productionRefusesManualModerationWithoutTheOverride() {
        val manual = validStagingConfig(environment = "production").copy(mediaModerationProvider = "manual")
        val prod = validStagingConfig(environment = "prod").copy(mediaModerationProvider = "MANUAL")

        assertEquals(listOf("MEDIA_MODERATION_MANUAL_FORBIDDEN"), manual.startupValidationIssues().map { it.code })
        assertEquals(listOf("MEDIA_MODERATION_MANUAL_FORBIDDEN"), prod.startupValidationIssues().map { it.code })
        assertEquals(
            emptyList(),
            manual.copy(mediaModerationManualInProductionAllowed = true).startupValidationIssues(),
        )
    }

    @Test
    fun stagingAndLocalMayRunManualModeration() {
        assertEquals(emptyList(), validStagingConfig().copy(mediaModerationProvider = "manual").startupValidationIssues())
        assertEquals(emptyList(), localConfig().copy(mediaModerationProvider = "manual").startupValidationIssues())
    }

    @Test
    fun cloudVisionWithoutCredentialsFailsStartupInProduction() {
        val issues =
            validStagingConfig(environment = "production")
                .copy(mediaGcsSigningServiceAccountPath = null, mediaGcsSigningServiceAccountJson = null)
                .startupValidationIssues()
                .map { it.code }

        assertTrue("MEDIA_SIGNING_CREDENTIALS_REQUIRED" in issues, "got $issues")
    }

    @Test
    fun moderationThresholdsMustBeKnownCeilings() {
        assertEquals(emptyList(), localConfig().copy(mediaModerationMaxAdult = "very_unlikely").startupValidationIssues())
        val badConfigs =
            listOf(
                localConfig().copy(mediaModerationMaxAdult = "UNLIKLEY"),
                localConfig().copy(mediaModerationMaxViolence = "VERY_LIKELY"),
                localConfig().copy(mediaModerationMaxViolence = "LIKELY"),
                localConfig().copy(mediaModerationMaxRacy = "UNKNOWN"),
                validStagingConfig().copy(mediaModerationMaxRacy = ""),
            )
        for (bad in badConfigs) {
            assertEquals(listOf("INVALID_MEDIA_MODERATION_THRESHOLD"), bad.startupValidationIssues().map { it.code })
        }
    }

    @Test
    fun anUnknownEnvironmentNameFailsStartup() {
        // A typo'd production name must not silently skip the production-only guards.
        assertEquals(
            listOf("UNKNOWN_ENVIRONMENT"),
            localConfig().copy(environment = "prodution").startupValidationIssues().map { it.code },
        )
        assertEquals(
            listOf("UNKNOWN_ENVIRONMENT"),
            localConfig().copy(environment = "").startupValidationIssues().map { it.code },
        )
        assertEquals(emptyList(), localConfig().copy(environment = " Local ").startupValidationIssues())
    }

    @Test
    fun moderationDefaultsToCloudVisionOnlyInStagingAndProduction() {
        assertEquals("cloud_vision", defaultMediaModerationProvider("staging"))
        assertEquals("cloud_vision", defaultMediaModerationProvider("prod"))
        assertEquals("cloud_vision", defaultMediaModerationProvider(" Production "))
        assertEquals("manual", defaultMediaModerationProvider("local"))
        assertEquals("manual", defaultMediaModerationProvider("test"))
    }

    @Test
    fun productionLikeEnvironmentsRequireAdminMfaRolesAndASecretPerActor() {
        // SEC-2: the shared admin token alone must never be enough in staging/production.
        for (environment in listOf("staging", "prod", "production")) {
            val valid = validStagingConfig(environment = environment)
            assertEquals(emptyList(), valid.startupValidationIssues(), environment)

            assertEquals(
                listOf("ADMIN_MFA_ENFORCEMENT_REQUIRED"),
                valid.copy(adminMfaEnforced = false).startupValidationIssues().map { it.code },
                environment,
            )
            assertEquals(
                listOf("ADMIN_ROLES_REQUIRED"),
                valid.copy(adminRoles = emptyMap()).startupValidationIssues().map { it.code },
                environment,
            )
            val missingSecret = valid.copy(adminMfaSecrets = mapOf("founder" to FOUNDER_TOTP_SECRET)).startupValidationIssues()
            assertEquals(listOf("ADMIN_MFA_SECRETS_REQUIRED"), missingSecret.map { it.code }, environment)
            assertTrue(missingSecret.single().message.contains("helper"), "names the actor without a secret")
            assertFalse(missingSecret.single().message.contains(FOUNDER_TOTP_SECRET), "never echoes a secret")
        }
    }

    @Test
    fun productionLikeAdminRolesMustBeSeniorOrOperatorWithAtLeastOneSenior() {
        // SEC-2 review: a role typo or an operators-only list would boot and then refuse every senior action.
        val typo = validStagingConfig().copy(adminRoles = mapOf("founder" to "seniro", "helper" to "operator"))
        val typoIssues = typo.startupValidationIssues()
        assertEquals(listOf("ADMIN_ROLES_INVALID", "ADMIN_SENIOR_REQUIRED"), typoIssues.map { it.code })
        val invalid = typoIssues.first { it.code == "ADMIN_ROLES_INVALID" }
        assertTrue(invalid.message.contains("founder"), "names the actor with the unknown role")
        assertFalse(invalid.message.contains("seniro"), "names the actor id, not the configured value")

        val unknownForHelper = validStagingConfig().copy(adminRoles = mapOf("founder" to "senior", "helper" to "admin"))
        assertEquals(listOf("ADMIN_ROLES_INVALID"), unknownForHelper.startupValidationIssues().map { it.code })

        val operatorsOnly = validStagingConfig().copy(adminRoles = mapOf("founder" to "operator", "helper" to "operator"))
        assertEquals(listOf("ADMIN_SENIOR_REQUIRED"), operatorsOnly.startupValidationIssues().map { it.code })

        // Local dev keeps its optional roles: nothing here applies outside staging/production.
        assertEquals(
            emptyList(),
            localConfig().copy(adminApiToken = "local-admin-token", adminRoles = mapOf("me" to "operator")).startupValidationIssues(),
        )
    }

    @Test
    fun anAdminTotpSecretMustBeWellFormedBase32OfAtLeastSixteenCharacters() {
        val tooShort = validStagingConfig().copy(adminMfaSecrets = mapOf("founder" to FOUNDER_TOTP_SECRET, "helper" to "JBSWY3DP"))
        val notBase32 = validStagingConfig().copy(adminMfaSecrets = mapOf("founder" to FOUNDER_TOTP_SECRET, "helper" to "not-base32-secret-value!"))

        assertEquals(listOf("ADMIN_MFA_SECRETS_REQUIRED"), tooShort.startupValidationIssues().map { it.code })
        assertEquals(listOf("ADMIN_MFA_SECRETS_REQUIRED"), notBase32.startupValidationIssues().map { it.code })
    }

    @Test
    fun localDevKeepsOptionalAdminMfaAndRoles() {
        assertEquals(emptyList(), localConfig().copy(adminApiToken = "local-admin-token").startupValidationIssues())
    }

    @Test
    fun productionLikeEnvironmentsRefuseApiProfiling() {
        // SEC-2: the profiling header is not a secret, so profiling is local/load-test only.
        assertEquals(
            listOf("API_PROFILING_FORBIDDEN"),
            validStagingConfig().copy(apiProfilingEnabled = true).startupValidationIssues().map { it.code },
        )
        assertEquals(emptyList(), localConfig().copy(apiProfilingEnabled = true).startupValidationIssues())
    }

    @Test
    fun productionLikeRtdnNeedsAStrongTokenAndTheOidcServiceAccount() {
        // SEC-4 (#14, #59, #18).
        val rtdn = validStagingConfig().copy(playStoreRtdnEnabled = true)
        assertEquals(
            listOf("PLAY_STORE_RTDN_TOKEN_WEAK"),
            rtdn.copy(playStoreRtdnWebhookToken = "replace-with-strong-random-token").startupValidationIssues().map { it.code },
        )
        assertEquals(
            listOf("PLAY_STORE_RTDN_TOKEN_WEAK"),
            rtdn.copy(playStoreRtdnWebhookToken = "short").startupValidationIssues().map { it.code },
        )
        assertEquals(
            listOf("PLAY_STORE_RTDN_TOKEN_WEAK"),
            rtdn.copy(playStoreRtdnWebhookToken = rtdn.adminApiToken).startupValidationIssues().map { it.code },
        )
        assertEquals(
            emptyList(),
            rtdn.copy(playStoreRtdnWebhookToken = "rtdnstagingruntimevalueabcdefghijklmnop").startupValidationIssues().map { it.code },
        )
        // A token plus an audience without the push service account: the OIDC half would trust any
        // Google-signed ID token for that audience.
        assertEquals(
            listOf("PLAY_STORE_RTDN_OIDC_EMAIL_REQUIRED"),
            rtdn
                .copy(
                    playStoreRtdnWebhookToken = "rtdnstagingruntimevalueabcdefghijklmnop",
                    playStoreRtdnOidcAudience = "https://api.example.com/v1/webhooks/play-store/rtdn",
                ).startupValidationIssues()
                .map { it.code },
        )
        assertEquals(
            emptyList(),
            rtdn
                .copy(
                    playStoreRtdnOidcAudience = "https://api.example.com/v1/webhooks/play-store/rtdn",
                    playStoreRtdnOidcServiceAccountEmail = "pubsub-push@example.iam.gserviceaccount.com",
                ).startupValidationIssues()
                .map { it.code },
        )
        // Local keeps the developer defaults.
        assertEquals(
            emptyList(),
            localConfig(playStoreRtdnEnabled = true).copy(playStoreRtdnWebhookToken = "short").startupValidationIssues(),
        )
    }

    @Test
    fun productionLikeEnvironmentsNeedAStrongDistinctPlayAccountIdKey() {
        // SEC-4 (#10).
        assertEquals(
            listOf("PLAY_STORE_ACCOUNT_ID_KEY_REQUIRED"),
            validStagingConfig().copy(playStoreAccountIdKey = "pynapli-local-dev-play-account-id-key").startupValidationIssues().map { it.code },
        )
        val config = validStagingConfig()
        assertEquals(
            listOf("PLAY_STORE_ACCOUNT_ID_KEY_REQUIRED"),
            config.copy(playStoreAccountIdKey = config.metInPersonTokenSecret).startupValidationIssues().map { it.code },
        )
        assertEquals(emptyList(), localConfig().startupValidationIssues())
    }

    @Test
    fun productionLikeRedisNeedsTlsWithPeerVerificationAndAuthOutsideTheUrl() {
        // SEC-6 (#57).
        val config = validStagingConfig()
        assertEquals(
            listOf("REDIS_TLS_REQUIRED"),
            config.copy(redisUrl = "redis://10.10.0.8:6379").startupValidationIssues().map { it.code },
        )
        assertEquals(
            listOf("REDIS_TLS_REQUIRED"),
            config.copy(redisUrl = "rediss://10.10.0.8:6378?verifyPeer=NONE").startupValidationIssues().map { it.code },
        )
        assertEquals(emptyList(), config.copy(redisUrl = "rediss://10.10.0.8:6378?verifyPeer=CA").startupValidationIssues())
        assertEquals(
            listOf("REDIS_AUTH_REQUIRED"),
            config.copy(redisPassword = null).startupValidationIssues().map { it.code },
        )
        assertEquals(
            listOf("REDIS_URL_CREDENTIALS_FORBIDDEN"),
            config.copy(redisUrl = "rediss://:inline-password@10.10.0.8:6378").startupValidationIssues().map { it.code },
        )
        assertEquals(
            listOf("REDIS_TLS_CA_CERT_INVALID"),
            config.copy(redisTlsCaCertPem = "not a certificate").startupValidationIssues().map { it.code },
        )
        assertEquals(emptyList(), config.copy(redisTlsCaCertPem = TEST_REDIS_CA_PEM).startupValidationIssues())
        // Local keeps plain redis:// with no password.
        assertEquals(emptyList(), localConfig().startupValidationIssues())
    }

    @Test
    fun validateForStartupThrowsAllIssueCodes() {
        val error = assertFailsWith<ServerConfigException> { stagingWithLocalDefaults().validateForStartup() }

        assertTrue(error.issues.size >= 10)
        assertTrue(error.message.orEmpty().contains("DATABASE_URL_NOT_PRODUCTION_SAFE"))
    }

    private fun localConfig(
        mediaDeliveryProvider: String = "signed_gcs",
        playStoreRtdnEnabled: Boolean = false,
        corsAllowedOrigins: List<String> = emptyList(),
    ): ServerConfig =
        ServerConfig(
            environment = "local",
            port = 8080,
            databaseUrl = "jdbc:postgresql://localhost:5432/pynapli_dev",
            databaseUser = "pynapli",
            databasePassword = "pynapli_dev_password",
            redisUrl = "redis://localhost:6379",
            mediaDeliveryProvider = mediaDeliveryProvider,
            playStoreRtdnEnabled = playStoreRtdnEnabled,
            corsAllowedOrigins = corsAllowedOrigins,
        )

    private fun stagingWithLocalDefaults(): ServerConfig =
        ServerConfig(
            environment = "staging",
            port = 8080,
            databaseUrl = "jdbc:postgresql://localhost:5432/pynapli_dev",
            databaseUser = "pynapli",
            databasePassword = "pynapli_dev_password",
            redisUrl = "redis://localhost:6379",
        )

    private fun validStagingConfig(
        environment: String = "staging",
        playStoreSandboxEnabled: Boolean = false,
        corsAllowedOrigins: List<String> = emptyList(),
    ): ServerConfig =
        ServerConfig(
            environment = environment,
            port = 8080,
            databaseUrl = "jdbc:postgresql:///pynapli_staging",
            databaseUser = "pynapli",
            databasePassword = "staging-db-password-abcdefghijklmnopqrstuvwxyz",
            databaseCloudSqlInstance = "pynapli-staging:us-central1:pynapli-postgres",
            redisUrl = "rediss://10.10.0.8:6378",
            redisPassword = "memorystore-auth-string-abcdefghijklmnop",
            mediaStorageProvider = "gcs",
            mediaStorageBucket = "pynapli-staging-media",
            mediaGcsSigningServiceAccountPath = "/secure/pynapli-media-signer.json",
            notificationPushProvider = "firebase",
            firebaseProjectId = "pynapli-staging",
            adminApiToken = "adminruntimevalueabcdefghijklmnopqrstuvwxyz",
            appCheckEnforced = true,
            appCheckProjectNumber = "209241465883",
            discoveryCursorSecret = "discoverystagingruntimevalue123456789",
            activityCursorSecret = "activitystagingruntimevalue123456789",
            swipeDeckTokenSecret = "swipedeckstagingruntimevalue123456789",
            metInPersonTokenSecret = "metinpersonstagingruntimevalue123456789",
            playStoreAccountIdKey = "playaccountidstagingruntimevalue123456789",
            contactBlockEmailKey = "contactblockemailstagingruntimevalue123456789",
            contactBlockTargetKey = "contactblocktargetstagingruntimevalue123456789",
            playStoreSandboxEnabled = playStoreSandboxEnabled,
            corsAllowedOrigins = corsAllowedOrigins,
            mediaModerationProvider = "cloud_vision",
            adminRoles = mapOf("founder" to "senior", "helper" to "operator"),
            adminMfaEnforced = true,
            adminMfaSecrets = mapOf("founder" to FOUNDER_TOTP_SECRET, "helper" to HELPER_TOTP_SECRET),
        )

    private companion object {
        const val FOUNDER_TOTP_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        const val HELPER_TOTP_SECRET = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP"

        // A throwaway self-signed test CA (public certificate only; its key was discarded).
        val TEST_REDIS_CA_PEM =
            """
                -----BEGIN CERTIFICATE-----
                MIIBlzCCAT2gAwIBAgIUR5Aeuq2nA/1G0IgT96HpVOxxfnkwCgYIKoZIzj0EAwIw
                IDEeMBwGA1UEAwwVcHluYXBsaS10ZXN0LXJlZGlzLWNhMCAXDTI2MTIxMjE3MjAy
                NloYDzIxMjYxMTE4MTcyMDI2WjAgMR4wHAYDVQQDDBVweW5hcGxpLXRlc3QtcmVk
                aXMtY2EwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAARC3fX/oH4A+mQ7dAnz8MCC
                IMchUYRXWbPbrptBV5xh8vftRlcafhFRnH3C2taDozLRwi3+oDo27nGvEmUvHjSO
                o1MwUTAdBgNVHQ4EFgQUK0JpKlci7pi1MW3kJyD6uJTppfEwHwYDVR0jBBgwFoAU
                K0JpKlci7pi1MW3kJyD6uJTppfEwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQD
                AgNIADBFAiEAprQVCXURmku/05G93NvlkJJRbHhfyAKs3rsk651PX8ECIE2nQHww
                Tc5TdDlpvHlbORggMBKRWgz37jxbdkRNEzML
                -----END CERTIFICATE-----
            """.trimIndent()
    }
}
