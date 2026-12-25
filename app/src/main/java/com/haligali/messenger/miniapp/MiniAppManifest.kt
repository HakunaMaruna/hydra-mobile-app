package com.haligali.messenger.miniapp

/**
 * Описание мини-приложения из каталога.
 * Код самого приложения остаётся встроенным (native),
 * а каталог управляет видимостью, версией, разрешениями,
 * рейтингом, числом пользователей и минимальными настройками.
 */
data class MiniAppManifest(
    val id: String,
    val title: String,
    val subtitle: String = "",
    // Описание из каталога (для карточки-превью и деталей).
    val description: String = "",
    val version: String = "1.0",
    // Тип приложения: "native" (Kotlin, встроено в APK) или "web" (HTML/JS по URL).
    val type: String = "native",
    // URL для веб-мини-приложений (http/https или file:///android_asset/...).
    val url: String = "",
    val permissions: List<String> = emptyList(),
    val featured: Boolean = false,
    // Рекомендовано Hydra (бейдж в каталоге).
    val recommended: Boolean = false,
    // Внешний вид: иконка/фото (URL или имя ресурса).
    val icon: String = "",
    val photo: String = "",
    // Рейтинг и аудитория (по аналогии с ботами).
    val ratingAvg: Double = -1.0,
    val ratingCount: Int = 0,
    val commentsCount: Int = 0,
    val users: Int = 0,
    val installs: Int = 0,
    // Минимальные настройки приложения (ключи/поля, которые оно использует).
    val settings: List<String> = emptyList(),
    // Режим открытия: true — полноэкранный overlay, false — bottom sheet.
    val fullscreen: Boolean = true,
    // Категория элемента для полок и фильтров (например, infrastructure, finance).
    val category: String = "",
    // Теги для поиска и ярлыков карточки.
    val tags: List<String> = emptyList(),
    // Бейджи карточки (например, "recommended", "popular", "new", "trend").
    val badges: List<String> = emptyList(),
    // Скриншоты (используются на экране детализации).
    val screenshots: List<String> = emptyList()
)