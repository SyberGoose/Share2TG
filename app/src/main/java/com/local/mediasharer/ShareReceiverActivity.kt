package com.local.mediasharer

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Временная заглушка перехватчика системного меню «Поделиться» для проверки intent-фильтра.
 */
class ShareReceiverActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Извлечение текста, переданного из внешнего приложения (YouTube / X)
        val sharedText = if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        } else {
            ""
        }

        val message = if (sharedText.isNotBlank()) {
            "Share2TG принял текст: $sharedText"
        } else {
            "Share2TG: входящая ссылка не обнаружена"
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}