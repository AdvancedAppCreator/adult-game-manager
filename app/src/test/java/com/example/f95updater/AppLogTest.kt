package com.example.f95updater

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogTest {
    @Test
    fun logRedactionRemovesCredentialsAndKeepsContext() {
        val redacted = redactLogText(
            "Authorization: Bearer secret-value " +
                "https://example.test/file?sig=abc123&token=xyz789 " +
                "github_pat_123456789012345678901234567890",
        )

        assertTrue(redacted.contains("Authorization: Bearer [redacted]"))
        assertTrue(redacted.contains("sig=[redacted]"))
        assertTrue(redacted.contains("token=[redacted]"))
        assertTrue(redacted.contains("[redacted-github-token]"))
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("xyz789"))
    }
}
