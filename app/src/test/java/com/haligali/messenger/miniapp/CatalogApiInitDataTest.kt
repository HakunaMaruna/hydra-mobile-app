package com.haligali.messenger.miniapp

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Юнит-тесты чистого парсинга ответа `POST /api/v1/miniapps/initdata`
 * (`CatalogApi.parseInitData`) — без сети/Android.
 */
class CatalogApiInitDataTest {

    @Test
    fun parsesSignedInitData() {
        val body = "{\"initData\":\"user=alice%40hydrachat.online&auth_date=1700000000" +
            "&query_id=q1&hash=abc\",\"auth_date\":1700000000,\"user\":\"alice@hydrachat.online\"}"
        assertEquals(
            "user=alice%40hydrachat.online&auth_date=1700000000&query_id=q1&hash=abc",
            CatalogApi.parseInitData(body)
        )
    }

    @Test
    fun trimsWhitespaceAroundInitData() {
        assertEquals("a=b", CatalogApi.parseInitData("{\"initData\":\"  a=b  \"}"))
    }

    @Test
    fun missingInitDataFieldReturnsEmpty() {
        assertEquals("", CatalogApi.parseInitData("{\"auth_date\":1}"))
    }

    @Test
    fun invalidOrEmptyJsonReturnsEmpty() {
        assertEquals("", CatalogApi.parseInitData("not json"))
        assertEquals("", CatalogApi.parseInitData(""))
    }
}
