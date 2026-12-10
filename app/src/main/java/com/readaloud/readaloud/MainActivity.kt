package com.readaloud.readaloud

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private var currentText = ""
    private var isPlaying = false
    private var isPaused = false

    // UI Elements
    private lateinit var tvContent: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnPlayPause: Button
    private lateinit var btnStop: Button
    private lateinit var seekSpeed: SeekBar
    private lateinit var seekPitch: SeekBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initViews()
        initTTS()
        handleIntent(intent)
    }

    private fun initViews() {
        tvContent = findViewById(R.id.tvContent)
        tvStatus = findViewById(R.id.tvStatus)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnStop = findViewById(R.id.btnStop)
        seekSpeed = findViewById(R.id.seekSpeed)
        seekPitch = findViewById(R.id.seekPitch)

        btnPlayPause.setOnClickListener { togglePlayPause() }
        btnStop.setOnClickListener { stopSpeaking() }

        seekSpeed.progress = 50 // 1.0x speed
        seekPitch.progress = 50 // 1.0x pitch
        seekSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (isPlaying && !isPaused) {
                    tts.setSpeechRate(progress / 50f)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
        seekPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (isPlaying && !isPaused) {
                    tts.setPitch(progress / 50f)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
    }

    private fun initTTS() {
        tts = TextToSpeech(this, this)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                runOnUiThread { updateStatus("Playing...") }
            }
            override fun onDone(utteranceId: String?) {
                runOnUiThread {
                    isPlaying = false
                    isPaused = false
                    btnPlayPause.text = "Play"
                    updateStatus("Ready")
                }
            }
            override fun onError(utteranceId: String?) {
                runOnUiThread {
                    isPlaying = false
                    isPaused = false
                    btnPlayPause.text = "Play"
                    updateStatus("Error")
                }
            }
        })
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.getDefault()
            updateStatus("Ready")
        } else {
            updateStatus("TTS Init Failed")
        }
    }

    private fun handleIntent(intent: Intent) {
        val action = intent.action
        val type = intent.type

        when {
            Intent.ACTION_SEND == action && type != null -> handleSendIntent(intent)
            Intent.ACTION_SEND_MULTIPLE == action && type != null -> handleSendMultipleIntent(intent)
            Intent.ACTION_VIEW == action -> handleViewIntent(intent)
        }
    }

    private fun handleSendIntent(intent: Intent) {
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)

        if (uri != null) {
            processUri(uri)
        } else if (text != null && text.isNotBlank()) {
            setContent(text, subject ?: "Shared Text")
        }
    }

    private fun handleSendMultipleIntent(intent: Intent) {
        val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        if (uris != null && uris.isNotEmpty()) {
            processUri(uris[0]) // Process first one for now
        }
    }

    private fun handleViewIntent(intent: Intent) {
        val uri = intent.data
        if (uri != null) {
            processUri(uri)
        }
    }

    private fun processUri(uri: Uri) {
        updateStatus("Loading...")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val text = when {
                    uri.toString().lowercase().endsWith(".pdf") ||
                    contentResolver.getType(uri)?.contains("pdf") == true -> extractPdfText(uri)
                    uri.scheme == "http" || uri.scheme == "https" -> fetchWebContent(uri)
                    else -> readTextFromUri(uri)
                }
                withContext(Dispatchers.Main) {
                    setContent(text, uri.lastPathSegment ?: "Content")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Failed to load: ${e.message}", Toast.LENGTH_LONG).show()
                    updateStatus("Error")
                }
            }
        }
    }

    private fun extractPdfText(uri: Uri): String {
        val inputStream: InputStream = contentResolver.openInputStream(uri)!!
        val tempFile = File(cacheDir, "temp.pdf")
        val outputStream = FileOutputStream(tempFile)
        inputStream.copyTo(outputStream)
        inputStream.close()
        outputStream.close()

        val document = org.apache.pdfbox.pdmodel.PDDocument.load(tempFile)
        val stripper = org.apache.pdfbox.text.PDFTextStripper()
        val text = stripper.getText(document)
        document.close()
        tempFile.delete()
        return text
    }

    private fun fetchWebContent(uri: Uri): String {
        val doc = org.jsoup.Jsoup.connect(uri.toString())
            .userAgent("Mozilla/5.0")
            .timeout(10000)
            .get()
        // Remove scripts, styles, nav, footer
        doc.select("script, style, nav, footer, header, aside, .ads, #ads").remove()
        return doc.body()?.text() ?: doc.text()
    }

    private fun readTextFromUri(uri: Uri): String {
        val inputStream = contentResolver.openInputStream(uri) ?: return ""
        return inputStream.reader().readText()
    }

    private fun setContent(text: String, title: String) {
        currentText = text.trim()
        tvContent.text = if (currentText.length > 5000)
            currentText.substring(0, 5000) + "...\n\n[Long content - tap Play to hear full text]"
        else currentText
        updateStatus("Loaded: $title (${currentText.length} chars)")
    }

    private fun togglePlayPause() {
        if (!isPlaying && !isPaused) {
            startSpeaking()
        } else if (isPlaying && !isPaused) {
            pauseSpeaking()
        } else if (isPaused) {
            resumeSpeaking()
        }
    }

    private fun startSpeaking() {
        if (currentText.isBlank()) {
            Toast.makeText(this, "No content to read", Toast.LENGTH_SHORT).show()
            return
        }
        val params = Bundle()
        params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "readaloud_utterance")
        tts.speak(currentText, TextToSpeech.QUEUE_FLUSH, params, "readaloud_utterance")
        isPlaying = true
        isPaused = false
        btnPlayPause.text = "Pause"
    }

    private fun pauseSpeaking() {
        tts.stop()
        isPaused = true
        btnPlayPause.text = "Resume"
        updateStatus("Paused")
    }

    private fun resumeSpeaking() {
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "readaloud_utterance")
        }
        tts.speak(currentText, TextToSpeech.QUEUE_FLUSH, params, "readaloud_utterance")
        isPaused = false
        btnPlayPause.text = "Pause"
        updateStatus("Playing...")
    }

    private fun stopSpeaking() {
        tts.stop()
        isPlaying = false
        isPaused = false
        btnPlayPause.text = "Play"
        updateStatus("Stopped")
    }

    private fun updateStatus(msg: String) {
        tvStatus.text = msg
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }
}