package com.haligali.messenger.miniapp

/**
 * Описание мини-приложения из каталога.
 * Код самого приложения остаётся встроенным (native),
 * а каталог управляет видимостью, версией и разрешениями.
 */
data class MiniAppManifest(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val version: String = "1.0",
    val permissions: List<String> = emptyList(),
    val featured: Boolean = false
)
