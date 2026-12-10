package com.readaloud.readaloud

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var tvContent: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnPlayPause: Button
    private lateinit var btnBubble: Button
    private lateinit var spinnerVoice: Spinner
    private var shownText: String? = null
    private var voiceNames: List<String> = emptyList()
    private var pendingBubble = false

    private val listener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Reader.init(this)

        tvContent = findViewById(R.id.tvContent)
        tvStatus = findViewById(R.id.tvStatus)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnBubble = findViewById(R.id.btnBubble)
        spinnerVoice = findViewById(R.id.spinnerVoice)

        btnPlayPause.setOnClickListener {
            if (Reader.state == Reader.State.IDLE && Reader.text.isBlank()) toast("Share a link, PDF or text, or use Paste & Read")
            else Reader.togglePause()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener { Reader.stop() }
        findViewById<Button>(R.id.btnBack).setOnClickListener { Reader.skip(-1) }
        findViewById<Button>(R.id.btnForward).setOnClickListener { Reader.skip(1) }
        findViewById<Button>(R.id.btnPaste).setOnClickListener { pasteAndRead() }
        findViewById<Button>(R.id.btnVoices).setOnClickListener { Reader.openVoiceInstaller(this) }
        btnBubble.setOnClickListener { toggleBubble() }

        // 0..100 -> 0.5x..2.0x speed and 0.5..1.5 pitch
        bindSeek(R.id.seekSpeed, ((Reader.rate - 0.5f) / 1.5f * 100).toInt()) { Reader.rate = 0.5f + it * 1.5f / 100 }
        bindSeek(R.id.seekPitch, ((Reader.pitch - 0.5f) * 100).toInt()) { Reader.pitch = 0.5f + it / 100f }

        spinnerVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                voiceNames.getOrNull(pos)?.takeIf { it != Reader.currentVoiceName() }?.let { Reader.selectVoice(it) }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        Reader.addListener(listener)
    }

    override fun onStop() {
        Reader.removeListener(listener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (pendingBubble && Settings.canDrawOverlays(this)) {
            pendingBubble = false
            ReaderService.send(this, ReaderService.ACTION_SHOW_BUBBLE)
            btnBubble.postDelayed({ render() }, 300)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    uri != null -> Reader.readUri(this, uri)
                    !text.isNullOrBlank() -> Reader.readInput(this, text, intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: "Shared text")
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.firstOrNull()?.let { Reader.readUri(this, it) }
            }
            Intent.ACTION_VIEW -> intent.data?.let { Reader.readUri(this, it) }
        }
        intent.action = null // don't re-read on rotation
    }

    private fun pasteAndRead() {
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (clip.isNullOrBlank()) toast("Clipboard is empty. Copy some text or a link first.")
        else Reader.readInput(this, clip, "Copied text")
    }

    private fun toggleBubble() {
        if (ReaderService.bubbleShown) {
            ReaderService.send(this, ReaderService.ACTION_HIDE_BUBBLE)
            btnBubble.postDelayed({ render() }, 300)
            return
        }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (Settings.canDrawOverlays(this)) {
            ReaderService.send(this, ReaderService.ACTION_SHOW_BUBBLE)
            btnBubble.postDelayed({ render() }, 300)
        } else {
            pendingBubble = true
            toast("Allow 'Display over other apps' for ReadAloud, then come back")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
    }

    private fun render() {
        tvStatus.text = Reader.status
        btnPlayPause.text = when (Reader.state) {
            Reader.State.SPEAKING -> "Pause"
            Reader.State.PAUSED -> "Resume"
            else -> "Play"
        }
        btnBubble.text = if (ReaderService.bubbleShown) "Hide floating bubble" else "Show floating bubble"
        if (shownText != Reader.text) {
            shownText = Reader.text
            tvContent.text = Reader.text.ifBlank {
                "Share a web link, PDF or text to ReadAloud.\n\n" +
                    "Or turn on the floating bubble: copy any text or link in any app, then tap the bubble. " +
                    "Tap again to pause, long-press to stop.\n\n" +
                    "You can also select text anywhere and choose \"Read Aloud\" from the menu."
            }
        }
        refreshVoices()
    }

    private fun refreshVoices() {
        val voices = Reader.indianVoices()
        val names = voices.map { it.name }
        if (names == voiceNames) return
        voiceNames = names
        val labels = voices.map { v ->
            val lang = if (v.locale.language == "hi") "Hindi" else "Indian English"
            val kind = if (v.isNetworkConnectionRequired) "natural, online" else "offline"
            "$lang • ${v.name.substringAfter("-x-").substringBefore("-")} • $kind"
        }.ifEmpty { listOf("No Indian voice yet — tap 'Get Indian voices'") }
        spinnerVoice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        names.indexOf(Reader.currentVoiceName()).takeIf { it >= 0 }?.let { spinnerVoice.setSelection(it) }
    }

    private fun bindSeek(id: Int, initial: Int, onChange: (Int) -> Unit) {
        val seek = findViewById<SeekBar>(id)
        seek.progress = initial.coerceIn(0, 100)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
