package com.haligali.messenger.miniapp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.View
import com.haligali.messenger.ui.WeatherMiniAppActivity

interface MiniApp {
    val id: String
    val title: String
    val subtitle: String

    fun open(activity: Activity) {
        MiniAppHost.show(activity, this)
    }

    fun open(context: Context) {
        val a = context as? Activity
        if (a != null) {
            open(a)
        } else {
            val i = Intent(context, WeatherMiniAppActivity::class.java)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        }
    }

    fun createView(activity: Activity): View

    fun createWidget(context: Context): View
}
