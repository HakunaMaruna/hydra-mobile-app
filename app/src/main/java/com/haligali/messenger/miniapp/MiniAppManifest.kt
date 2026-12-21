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
    val version: String = "1.0",
    val permissions: List<String> = emptyList(),
    val featured: Boolean = false,
    // Внешний вид: иконка/фото (URL или имя ресурса).
    val icon: String = "",
    val photo: String = "",
    // Рейтинг и аудитория (по аналогии с ботами).
    val ratingAvg: Double = -1.0,
    val ratingCount: Int = 0,
    val users: Int = 0,
    val installs: Int = 0,
    // Минимальные настройки приложения (ключи/поля, которые оно использует).
    val settings: List<String> = emptyList()
)