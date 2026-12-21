package com.haligali.messenger.miniapp

import android.content.Context

object MiniAppRegistry {
    val apps: List<MiniApp> = listOf(WeatherMiniApp)

    fun byId(id: String): MiniApp? = apps.firstOrNull { it.id == id }

    fun open(context: Context, id: String) {
        byId(id)?.open(context)
    }
}
