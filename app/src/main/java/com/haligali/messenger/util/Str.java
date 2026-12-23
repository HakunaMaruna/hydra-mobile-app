package com.haligali.messenger.util;

import android.content.Context;

/**
 * Доступ к строкам из кода без Activity-контекста.
 *
 * Зачем: локализованные сообщения нужны и в статических утилитах
 * (XmppManager, MessageProcessor, StickerStore и т.п.), где Context не передаётся.
 * App сохраняет application context в {@link #init(Context)} при старте процесса.
 * Если init ещё не вызывался (юнит-тесты, ранние вызовы), возвращаем пустую строку,
 * а не падаем.
 */
public final class Str {
    private static volatile Context app;

    private Str() {}

    /** Вызывается из App.onCreate(); хранит только application context. */
    public static void init(Context context) {
        if (context != null) app = context.getApplicationContext();
    }

    /** Строка по id; при отсутствии контекста — пустая строка. */
    public static String get(int resId) {
        final Context c = app;
        return c == null ? "" : c.getString(resId);
    }

    /** Форматированная строка по id; при отсутствии контекста — пустая строка. */
    public static String get(int resId, Object... args) {
        final Context c = app;
        return c == null ? "" : c.getString(resId, args);
    }
}
