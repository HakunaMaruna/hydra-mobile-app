package com.haligali.messenger.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/**
 * Добавляет свайп-навигацию по закреплённым сообщениям в панели pinnedBar.
 *
 * Логика:
 * - Горизонтальный свайп влево = следующий закреп (более старый)
 * - Горизонтальный свайп вправо = предыдущий закреп (более новый)
 * - Анимация перехода: лёгкий fade + сдвиг
 * - При тапе без свайпа срабатывает jumpToMessage
 *
 * Свайп-порог настроен для комфортного срабатывания без конфликта с вертикальным скроллом.
 *
 * @param onSwipeLeft Runnable для совместимости с Java method references (void -> Unit).
 * @param onSwipeRight Runnable для совместимости с Java method references.
 * @param onTap Runnable для совместимости с Java method references.
 */
class PinnedBarSwipeHelper(
    private val context: Context,
    private val textAreaView: View,
    private val onSwipeLeft: Runnable,
    private val onSwipeRight: Runnable,
    private val onTap: Runnable
) {
    // Минимальное расстояние свайпа и скорость
    private val swipeThresholdPx = (48 * context.resources.displayMetrics.density).toInt()
    private val velocityThreshold = 150f

    // Анимация перехода: лёгкая, 180ms, DecelerateInterpolator (ease-out)
    private val animDuration = 180L
    private val animInterpolator = DecelerateInterpolator()

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        /**
         * onFling: горизонтальный свайп с достаточной скоростью/дистанцией
         * переключает закреп с анимацией slide-out / slide-in.
         */
        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            val e1Safe = e1 ?: return false
            val dx = e2.x - e1Safe.x
            val dy = e2.y - e1Safe.y
            // Игнорируем вертикальные жесты
            if (abs(dy) > abs(dx)) return false
            // Свайп влево: dx < 0, показываем более старый (index + 1)
            if (dx < -swipeThresholdPx || (dx < 0 && abs(velocityX) > velocityThreshold)) {
                performHapticFeedback()
                animateOut(goingLeft = true) { onSwipeLeft.run() }
                return true
            }
            // Свайп вправо: dx > 0, показываем более новый (index - 1)
            if (dx > swipeThresholdPx || (dx > 0 && abs(velocityX) > velocityThreshold)) {
                performHapticFeedback()
                animateOut(goingLeft = false) { onSwipeRight.run() }
                return true
            }
            return false
        }

        /**
         * onSingleTapConfirmed: одиночный тап → переход к закреплённому сообщению.
         */
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onTap.run()
            return true
        }

        /**
         * onDown: обязательно возвращаем true, чтобы fling/tap работали.
         */
        override fun onDown(e: MotionEvent): Boolean = true
    })

    /**
     * Лёгкая тактильная обратная связь при свайпе (если доступно).
     */
    private fun performHapticFeedback() {
        @Suppress("DEPRECATION")
        val feedbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.GESTURE_END
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        textAreaView.performHapticFeedback(feedbackType, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
    }

    /**
     * Анимация slide-out + вызов callback + slide-in.
     * @param goingLeft true = свайп влево, контент уходит влево и возвращается справа.
     */
    private fun animateOut(goingLeft: Boolean, callback: () -> Unit) {
        val translateDistance = textAreaView.width * 0.25f
        val outX = if (goingLeft) -translateDistance else translateDistance
        val inX = if (goingLeft) translateDistance else -translateDistance

        textAreaView.animate().cancel()
        textAreaView.animate()
            .translationX(outX)
            .alpha(0.4f)
            .setDuration(animDuration / 2)
            .setInterpolator(animInterpolator)
            .withEndAction {
                // Выполняем callback (меняем данные)
                callback()
                // Слайд-ин с обратной стороны
                textAreaView.translationX = inX
                textAreaView.alpha = 0.4f
                textAreaView.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(animDuration / 2)
                    .setInterpolator(animInterpolator)
                    .start()
            }
            .start()
    }

    /**
     * Привязать обработку касаний к textAreaView.
     * Вызывать в setupPinnedBar() после findViewById.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        textAreaView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            // Возвращаем true, чтобы перехватить жест
            true
        }
    }

    /**
     * Вызвать при смене закрепа извне (например, при unpin), чтобы сбросить анимацию.
     */
    fun resetAnimation() {
        textAreaView.animate().cancel()
        textAreaView.translationX = 0f
        textAreaView.alpha = 1f
    }
}
