package com.haligali.messenger.miniapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Юнит-тесты чистой логики виджетов и бейджа — без Android UI/Robolectric.
 * Покрывают reorder (перестановку порядка) и форматирование счётчика непрочитанных.
 */
class WidgetLayoutLogicTest {

    // --- reorder ---

    @Test
    fun moveRightReordersNeighbours() {
        assertEquals(listOf("b", "a", "c"), WidgetLayoutLogic.move(listOf("a", "b", "c"), 0, 1))
    }

    @Test
    fun moveToFrontKeepsRestOrder() {
        assertEquals(listOf("c", "a", "b"), WidgetLayoutLogic.move(listOf("a", "b", "c"), 2, 0))
    }

    @Test
    fun moveToEndKeepsRestOrder() {
        assertEquals(listOf("a", "c", "b"), WidgetLayoutLogic.move(listOf("a", "b", "c"), 1, 2))
    }

    @Test
    fun moveOutOfRangeFromIsNoop() {
        val list = listOf("a", "b", "c")
        assertEquals(list, WidgetLayoutLogic.move(list, 5, 0))
        assertEquals(list, WidgetLayoutLogic.move(list, -1, 1))
    }

    @Test
    fun moveClampsTargetIndex() {
        assertEquals(listOf("a", "c", "b"), WidgetLayoutLogic.move(listOf("a", "b", "c"), 1, 99))
        assertEquals(listOf("b", "a", "c"), WidgetLayoutLogic.move(listOf("a", "b", "c"), 1, -5))
    }

    @Test
    fun moveToSameIndexKeepsList() {
        val list = listOf("a", "b", "c")
        assertEquals(list, WidgetLayoutLogic.move(list, 1, 1))
    }

    @Test
    fun moveDoesNotMutateInput() {
        val input = listOf("a", "b", "c")
        WidgetLayoutLogic.move(input, 0, 2)
        assertEquals(listOf("a", "b", "c"), input)
    }

    // --- badge ---

    @Test
    fun badgeHiddenWhenNoUnread() {
        assertNull(WidgetLayoutLogic.badgeLabel(0))
        assertNull(WidgetLayoutLogic.badgeLabel(-3))
    }

    @Test
    fun badgeShowsExactCountUpToNinetyNine() {
        assertEquals("1", WidgetLayoutLogic.badgeLabel(1))
        assertEquals("29", WidgetLayoutLogic.badgeLabel(29))
        assertEquals("99", WidgetLayoutLogic.badgeLabel(99))
    }

    @Test
    fun badgeCapsAt99Plus() {
        assertEquals("99+", WidgetLayoutLogic.badgeLabel(100))
        assertEquals("99+", WidgetLayoutLogic.badgeLabel(1234))
    }
}
