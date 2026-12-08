package com.nanotec.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SafeErrorSanitizerTest {
    @Test
    fun `credentials and extra lines are redacted`() {
        val sanitized = SafeErrorSanitizer.sanitize("Bearer abcdefghijklmnop\nsecret second line")
        assertEquals("[REDACTED]", sanitized)
        assertFalse(sanitized.contains("abcdefghijklmnop"))
    }
}
