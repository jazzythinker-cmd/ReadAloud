package com.readaloud.readaloud

import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Invisible activity. Two entry points:
 *  - "Read Aloud" in any app's text-selection menu (ACTION_PROCESS_TEXT)
 *  - tapping the floating bubble: reads whatever was copied (text or a link)
 * Android 10+ only lets the focused app read the clipboard, hence this activity.
 */
class ClipboardReadActivity : AppCompatActivity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Reader.init(this)
        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            handled = true
            val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
            Reader.readInput(this, selected, "Selected text")
            finish()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (clip.isBlank()) {
            Toast.makeText(this, "Copy some text or a link first, then tap the bubble", Toast.LENGTH_LONG).show()
        } else {
            Reader.readInput(this, clip, "Copied text")
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
