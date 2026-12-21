package com.aurorashelf.app.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgeConfirmationPolicyTest {
    private val declared = listOf("jable.tv", "fs1.app")

    @Test
    fun enforcesHttps443WithoutUserInfo() {
        assertNull(AgeConfirmationPolicy.allowedHttpsHost("http://jable.tv/videos/1"))
        assertNull(AgeConfirmationPolicy.allowedHttpsHost("https://jable.tv:8443/videos/1"))
        assertNull(AgeConfirmationPolicy.allowedHttpsHost("https://user:pass@jable.tv/videos/1"))
        assertTrue(AgeConfirmationPolicy.allowedHttpsHost("https://sub.jable.tv/videos/1") == "sub.jable.tv")
    }

    @Test
    fun deniesWhenAdultNotConfirmedOrCrossHostOrGenerationRepeated() {
        assertFalse(
            AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed = false,
                targetUrl = "https://jable.tv/videos/1",
                currentUrl = "https://jable.tv/videos/1",
                declaredDomains = declared,
                submissionsSoFar = 0,
                alreadySubmittedThisGeneration = false,
            ),
        )
        assertFalse(
            AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed = true,
                targetUrl = "https://jable.tv/videos/1",
                currentUrl = "https://evil.example/videos/1",
                declaredDomains = declared,
                submissionsSoFar = 0,
                alreadySubmittedThisGeneration = false,
            ),
        )
        assertFalse(
            AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed = true,
                targetUrl = "https://jable.tv/videos/1",
                currentUrl = "https://jable.tv/videos/1",
                declaredDomains = declared,
                submissionsSoFar = AgeConfirmationPolicy.MAX_SUBMISSIONS,
                alreadySubmittedThisGeneration = false,
            ),
        )
        assertFalse(
            AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed = true,
                targetUrl = "https://jable.tv/videos/1",
                currentUrl = "https://jable.tv/videos/1",
                declaredDomains = declared,
                submissionsSoFar = 1,
                alreadySubmittedThisGeneration = true,
            ),
        )
        assertTrue(
            AgeConfirmationPolicy.canRunDeclarativeConfirmation(
                adultConfirmed = true,
                targetUrl = "https://jable.tv/videos/1",
                currentUrl = "https://jable.tv/videos/1",
                declaredDomains = declared,
                submissionsSoFar = 1,
                alreadySubmittedThisGeneration = false,
            ),
        )
    }

    @Test
    fun checksRequiredCookiesCaseSensitivelyWithNonBlankValues() {
        assertTrue(AgeConfirmationPolicy.requiredCookiesPresent("age=1; session=abc", listOf("age", "session")))
        assertFalse(AgeConfirmationPolicy.requiredCookiesPresent("age=; session=abc", listOf("age")))
        assertFalse(AgeConfirmationPolicy.requiredCookiesPresent("other=1", listOf("age")))
        assertTrue(AgeConfirmationPolicy.requiredCookiesPresent("", emptyList()))
    }
}
