package com.haligali.messenger.miniapp

/**
 * Чистая (без Android API) логика раскладки виджетов и форматирования бейджа.
 *
 * Вынесена отдельно, чтобы покрывать её юнит-тестами без UI/Robolectric:
 * - [move] — перестановка элемента списка (reorder виджетов на главной);
 * - [badgeLabel] — текст счётчика непрочитанных на иконке «Чаты» (с потолком «99+»).
 *
 * Порядок виджетов храним по стабильным id, поэтому перестановка — операция над списком id.
 */
object WidgetLayoutLogic {

    /**
     * Переставляет элемент с позиции [from] на позицию [to].
     * Если [from] вне списка — возвращает список без изменений;
     * [to] при этом прижимается к допустимому диапазону индексов.
     */
    fun move(items: List<String>, from: Int, to: Int): List<String> {
        if (from !in items.indices) return items
        val target = to.coerceIn(0, items.size - 1)
        if (from == target) return items
        val result = items.toMutableList()
        val moved = result.removeAt(from)
        result.add(target, moved)
        return result
    }

    /**
     * Текст бейджа непрочитанных.
     * @return null — непрочитанных нет (бейдж скрыт); «99+» — больше 99; иначе число строкой.
     */
    fun badgeLabel(count: Int): String? = when {
        count <= 0 -> null
        count > 99 -> "99+"
        else -> count.toString()
    }
}
