package com.readaloud.readaloud

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs

/**
 * Keeps reading alive in the background (media notification) and hosts the floating bubble.
 * Bubble: tap = read what you copied (text or a link) / pause-resume while reading,
 * long-press = stop, drag = move.
 */
class ReaderService : Service() {

    companion object {
        private const val CHANNEL_ID = "tts_channel"
        private const val NOTIFICATION_ID = 1
        const val ACTION_SHOW_BUBBLE = "show_bubble"
        const val ACTION_HIDE_BUBBLE = "hide_bubble"
        const val ACTION_TOGGLE = "toggle"
        const val ACTION_STOP = "stop"
        const val ACTION_SYNC = "sync"

        var bubbleShown = false; private set

        fun ensureRunning(ctx: Context) = send(ctx, ACTION_SYNC)

        fun send(ctx: Context, action: String) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, ReaderService::class.java).setAction(action))
            } catch (e: Exception) {
                // Background-start restrictions: reading still works while the app/bubble is visible.
            }
        }
    }

    private lateinit var wm: WindowManager
    private var bubble: ImageView? = null
    private var started = false
    private val listener: () -> Unit = { onReaderChanged() }

    override fun onCreate() {
        super.onCreate()
        Reader.init(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground() // must happen promptly after startForegroundService
        when (intent?.action) {
            ACTION_SHOW_BUBBLE -> showBubble()
            ACTION_HIDE_BUBBLE -> hideBubble()
            ACTION_TOGGLE -> Reader.togglePause()
            ACTION_STOP -> Reader.stop()
        }
        if (!started) { started = true; Reader.addListener(listener) } // also runs onReaderChanged()
        else onReaderChanged()
        return START_NOT_STICKY
    }

    private fun onReaderChanged() {
        updateBubbleLook()
        val active = Reader.state == Reader.State.SPEAKING || Reader.state == Reader.State.LOADING ||
            Reader.state == Reader.State.PAUSED
        if (!active && bubble == null) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }
    }

    // ---------- Notification ----------

    private fun startInForeground() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
    }

    private fun pending(action: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, ReaderService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
        .setContentTitle(Reader.title.ifBlank { "ReadAloud" })
        .setContentText(Reader.status)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 10, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
        )
        .addAction(
            if (Reader.state == Reader.State.SPEAKING) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (Reader.state == Reader.State.SPEAKING) "Pause" else "Resume",
            pending(ACTION_TOGGLE, 1)
        )
        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", pending(ACTION_STOP, 2))
        .apply { if (bubble != null) addAction(android.R.drawable.ic_menu_view, "Hide bubble", pending(ACTION_HIDE_BUBBLE, 3)) }
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .setSilent(true)
        .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Reading aloud", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    // ---------- Floating bubble ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null) return
        if (!Settings.canDrawOverlays(this)) return
        val size = (56 * resources.displayMetrics.density).toInt()
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = resources.displayMetrics.heightPixels / 3
        }
        val view = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher_round)
            val pad = size / 8
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
            elevation = 8f
            contentDescription = "ReadAloud bubble"
        }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val handler = Handler(Looper.getMainLooper())
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var moved = false; var longPressed = false
        val longPress = Runnable {
            longPressed = true
            Reader.stop()
            view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y
                    moved = false; longPressed = false
                    handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (moved || abs(dx) > slop || abs(dy) > slop) {
                        moved = true
                        handler.removeCallbacks(longPress)
                        params.x = startX + dx.toInt(); params.y = startY + dy.toInt()
                        wm.updateViewLayout(v, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (moved) snapToEdge(v, params) else if (!longPressed) onBubbleTap()
                }
                MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(longPress)
            }
            true
        }
        wm.addView(view, params)
        bubble = view
        bubbleShown = true
        updateBubbleLook()
    }

    private fun snapToEdge(v: android.view.View, p: WindowManager.LayoutParams) {
        val screenW = resources.displayMetrics.widthPixels
        p.x = if (p.x + v.width / 2 < screenW / 2) 0 else screenW - v.width
        wm.updateViewLayout(v, p)
    }

    private fun onBubbleTap() {
        when (Reader.state) {
            Reader.State.SPEAKING, Reader.State.PAUSED -> Reader.togglePause()
            else -> startActivity(
                Intent(this, ClipboardReadActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        }
    }

    private fun updateBubbleLook() {
        val b = bubble ?: return
        val color = when (Reader.state) {
            Reader.State.SPEAKING -> 0xFFFF7A00.toInt() // saffron while reading
            Reader.State.PAUSED -> 0xFF9E9E9E.toInt()
            Reader.State.LOADING -> 0xFF2196F3.toInt()
            Reader.State.IDLE -> 0xFF018786.toInt()
        }
        (b.background as? GradientDrawable)?.setColor(color)
    }

    private fun hideBubble() {
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble = null
        bubbleShown = false
    }

    override fun onDestroy() {
        Reader.removeListener(listener)
        hideBubble()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
