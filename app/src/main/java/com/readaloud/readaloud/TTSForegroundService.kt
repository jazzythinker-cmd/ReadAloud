package com.readaloud.readaloud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import java.util.Locale
import android.os.Bundle

class TTSForegroundService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val CHANNEL_ID = "tts_channel"
        const val NOTIFICATION_ID = 1
        const val ACTION_PLAY = "action_play"
        const val ACTION_PAUSE = "action_pause"
        const val ACTION_STOP = "action_stop"
        const val EXTRA_TEXT = "extra_text"
    }

    private lateinit var tts: TextToSpeech
    private var currentText = ""
    private var isPaused = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        tts = TextToSpeech(this, this)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onDone(utteranceId: String?) {
                stopForeground(true)
                stopSelf()
            }
            override fun onError(utteranceId: String?) {
                stopForeground(true)
                stopSelf()
            }
            override fun onStart(utteranceId: String?) {}
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val text = intent?.getStringExtra(EXTRA_TEXT)

        when (action) {
            ACTION_PLAY -> {
                if (text != null && text.isNotBlank()) {
                    currentText = text
                    speakText()
                } else if (currentText.isNotBlank() && isPaused) {
                    tts.speak(currentText, TextToSpeech.QUEUE_FLUSH, null, "tts_service_utterance")
                    isPaused = false
                    updateNotification(false)
                }
            }
            ACTION_PAUSE -> {
                tts.stop()
                isPaused = true
                updateNotification(true)
            }
            ACTION_STOP -> {
                tts.stop()
                stopForeground(true)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun speakText() {
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "tts_service_utterance")
        }
        tts.speak(currentText, TextToSpeech.QUEUE_FLUSH, params, "tts_service_utterance")
        isPaused = false
        updateNotification(false)
    }

    private fun updateNotification(paused: Boolean) {
        val playPauseIntent = Intent(this, TTSForegroundService::class.java).apply {
            action = if (paused) ACTION_PLAY else ACTION_PAUSE
            putExtra(EXTRA_TEXT, currentText)
        }
        val playPausePendingIntent = PendingIntent.getService(
            this, 0, playPauseIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, TTSForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ReadAloud")
            .setContentText(if (paused) "Paused - Tap to resume" else "Playing - Tap to pause")
            .setSmallIcon(R.mipmap.ic_launcher)
            .addAction(
                NotificationCompat.Action.Builder(
                    IconCompat.createWithResource(this, R.mipmap.ic_launcher),
                    if (paused) "Resume" else "Pause",
                    playPausePendingIntent
                ).build()
            )
            .addAction(
                NotificationCompat.Action.Builder(
                    IconCompat.createWithResource(this, R.mipmap.ic_launcher),
                    "Stop",
                    stopPendingIntent
                ).build()
            )
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Text-to-Speech",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "ReadAloud TTS playback"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts.language = Locale.getDefault()
        }
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}