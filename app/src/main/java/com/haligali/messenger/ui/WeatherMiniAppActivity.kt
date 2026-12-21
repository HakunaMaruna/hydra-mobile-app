package com.haligali.messenger.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.haligali.messenger.miniapp.WeatherMiniApp

class WeatherMiniAppActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(WeatherMiniApp.createView(this))
    }
}
