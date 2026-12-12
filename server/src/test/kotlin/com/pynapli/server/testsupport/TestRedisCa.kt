package com.pynapli.server.testsupport

/** A throwaway self-signed CA certificate for Redis TLS config tests (public certificate only; its key was discarded). */
object TestRedisCa {
    val PEM =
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
