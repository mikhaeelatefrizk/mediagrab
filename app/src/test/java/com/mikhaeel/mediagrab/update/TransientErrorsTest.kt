package com.mikhaeel.mediagrab.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransientErrorsTest {

    @Test
    fun `timeouts throttling and server errors are transient`() {
        listOf(408, 429, 500, 502, 503, 504).forEach { code ->
            assertTrue("$code should be transient", isTransientHttpCode(code))
        }
    }

    @Test
    fun `client errors are not transient`() {
        listOf(400, 401, 403, 404, 416, 422).forEach { code ->
            assertFalse("$code should not be transient", isTransientHttpCode(code))
        }
    }
}
