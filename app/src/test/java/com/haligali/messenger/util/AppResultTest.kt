package com.haligali.messenger.util

import org.junit.Assert.*
import org.junit.Test

/**
 * JVM contract tests for P1-02 Result wrapper over existing AppException.
 */
class AppResultTest {

    @Test
    fun ok_wrapsValue() {
        val r = AppResult.ok("hi")
        assertTrue(r.isOk)
        assertFalse(r.isErr)
        val ok = r as AppResult.Ok
        assertEquals("hi", ok.value)
    }

    @Test
    fun err_wrapsCodeAndMessage() {
        val r = AppResult.err(AppException(AppException.Code.NETWORK, "no net"))
        assertTrue(r.isErr)
        val err = r as AppResult.Err
        assertEquals(AppException.Code.NETWORK, err.error.code)
        assertEquals("no net", err.error.message)
    }

    @Test
    fun err_factory_setsUnknownByDefault() {
        val r = AppResult.err("boom")
        val err = r as AppResult.Err
        assertEquals(AppException.Code.UNKNOWN, err.error.code)
        assertEquals("boom", err.error.message)
    }

    @Test
    fun map_transformsOkOnly() {
        val mapped = AppResult.ok(2).map { it * 3 }
        assertTrue(mapped.isOk)
        assertEquals(6, (mapped as AppResult.Ok).value)

        val err: AppResult<Int> = AppResult.err(AppException(AppException.Code.TIMEOUT, "t"))
        val mappedErr = err.map { it * 3 }
        assertTrue(mappedErr.isErr)
    }
}
