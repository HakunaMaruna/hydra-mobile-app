package com.haligali.messenger.util;

import android.content.Context;
import android.graphics.Color;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;

/**
 * Детерминированная палитра буквенных аватаров (в духе Telegram).
 *
 * Один и тот же собеседник/бот всегда получает один и тот же цвет в списке
 * чатов и каталоге, а разные — различимые цвета. Все оттенки насыщенные и
 * достаточно тёмные, чтобы белая буква читалась в обеих темах.
 */
public final class AvatarPalette {
    private static final int[] COLORS = {
            R.color.hg_avatar_1,
            R.color.hg_avatar_2,
            R.color.hg_avatar_3,
            R.color.hg_avatar_4,
            R.color.hg_avatar_5,
            R.color.hg_avatar_6,
            R.color.hg_avatar_7,
    };

    private AvatarPalette() {}

    /** Цвет аватара для ключа (JID, id бота, имя чата). Никогда не бросает на null. */
    public static int colorFor(Context ctx, String key) {
        if (key == null) key = "";
        // Стабильный неотрицательный хэш: Java String.hashCode одинаков на всех запусках.
        // Перемешиваем биты (Murmur3 finalizer), иначе короткие ключи вида
        // "@bob"/"@events" чаще попадают в соседние слоты и цвета повторяются.
        int h = key.hashCode();
        h ^= (h >>> 16);
        h *= 0x7feb352d;
        h ^= (h >>> 15);
        int idx = (h & 0x7fffffff) % COLORS.length;
        return ContextCompat.getColor(ctx, COLORS[idx]);
    }

    /** Красит TextView-аватар: сплошной цвет палитры + белая буква (для квадратных иконок). */
    public static void apply(TextView avatar, Context ctx, String key) {
        if (avatar == null) return;
        avatar.setBackgroundColor(colorFor(ctx, key));
        avatar.setTextColor(Color.WHITE);
    }

    /** Перекрашивает существующий фон-овал (shape avatar_bg), сохраняя форму. */
    public static void tint(TextView avatar, Context ctx, String key) {
        if (avatar == null) return;
        avatar.setBackgroundTintList(android.content.res.ColorStateList.valueOf(colorFor(ctx, key)));
        avatar.setTextColor(Color.WHITE);
    }
}
