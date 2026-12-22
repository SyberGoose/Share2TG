package com.local.mediasharer

import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Временная заглушка главного экрана для проверки сборки каркаса на Этапе 1.
 */
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val statusView = TextView(this).apply {
            text = "Share2TG — каркас Этапа 1 собран успешно.\nПоделитесь ссылкой из YouTube или X для проверки приёма."
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        setContentView(statusView)
    }
}