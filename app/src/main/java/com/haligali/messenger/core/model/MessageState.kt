package com.haligali.messenger.core.model

/**
 * Доменное состояние сообщения (P3-01).
 *
 * Содержит только безопасные для отображения/логики флаги без transport-деталей.
 *
 * @property delivery Текущее состояние доставки/прочтения.
 * @property edited Сообщение было отредактировано.
 * @property deleted Сообщение удалено/помечено как удалённое локально или удалённо.
 * @property encrypted Сообщение было зашифровано (например OMEMO) на транспортном уровне.
 */
data class MessageState(
    val delivery: DeliveryState = DeliveryState.PENDING,
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val encrypted: Boolean = false
) {
    /**
     * Можно ли считать сообщение финально подтверждённым для получателя.
     */
    val isAcknowledgedByPeer: Boolean
        get() = delivery == DeliveryState.DELIVERED || delivery == DeliveryState.READ
}
