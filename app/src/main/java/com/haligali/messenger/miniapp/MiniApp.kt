package com.haligali.messenger.miniapp

import android.content.Context
import android.view.View

interface MiniApp {
    val id: String
    val title: String
    val subtitle: String

    fun open(context: Context)

    fun createWidget(context: Context): View
}
