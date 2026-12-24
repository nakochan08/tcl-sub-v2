package com.personal.tclsuboverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.io.File

object OverlayController {
    @Volatile
    var instance: OverlayService? = null
    @Volatile
    var webServer: LocalWebServer? = null
    var onStateChanged: (() -> Unit)? = null

    fun notifyChanged() {
        Handler(Looper.getMainLooper()).post {
            onStateChanged?.invoke()
        }
    }

    fun startServiceAndPlay(context: Context, fileName: String) {
        val intent = Intent(context, OverlayService::class.java).apply {
            action = OverlayService.ACTION_PLAY_FILE
            putExtra(OverlayService.EXTRA_FILE_NAME, fileName)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun ensureServerStarted(context: Context) {
        val intent = Intent(context, OverlayService::class.java).apply {
            action = OverlayService.ACTION_ENSURE_RUNNING
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun stopOverlay(context: Context) {
        instance?.clearPlayback()
        notifyChanged()
    }
}

class OverlayService : Service() {

    companion object {
        const val ACTION_ENSURE_RUNNING = "com.personal.tclsuboverlay.ENSURE_RUNNING"
        const val ACTION_PLAY_FILE = "com.personal.tclsuboverlay.PLAY_FILE"
        const val EXTRA_FILE_NAME = "file_name"
    }

    private var windowManager: WindowManager? = null
    private var subtitleView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    var cues: List<SubtitleCue> = emptyList()
        private set

    @Volatile
    var currentFileName: String? = null
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    var isOverlayVisible: Boolean = false
        private set

    @Volatile
    var style: SubtitleStyle = SubtitleStyle()
        private set

    @Volatile
    private var basePositionMs: Long = 0L

    @Volatile
    private var anchorRealtimeMs: Long = 0L

    @Volatile
    var lastRenderedText: String = ""
        private set

    private val tickRunnable = object : Runnable {
        override fun run() {
            updateDisplayedCue()
            handler.postDelayed(this, 60L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        OverlayController.instance = this
        style = SubtitleStore.loadStyle(this)
        startForegroundNotification()
        initOverlayView()
        startWebServerIfNeeded()
        handler.post(tickRunnable)
        OverlayController.notifyChanged()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startWebServerIfNeeded()
        if (intent?.action == ACTION_PLAY_FILE) {
            val fileName = intent.getStringExtra(EXTRA_FILE_NAME)
            if (!fileName.isNullOrEmpty()) {
                loadAndStart(fileName)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        OverlayController.webServer?.stop()
        OverlayController.webServer = null
        OverlayController.instance = null
        subtitleView?.let { v ->
            try {
                windowManager?.removeView(v)
            } catch (_: Exception) {
            }
        }
        subtitleView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startWebServerIfNeeded() {
        if (OverlayController.webServer == null) {
            OverlayController.webServer = LocalWebServer(applicationContext, 8080).also {
                it.start()
            }
        }
    }

    private fun startForegroundNotification() {
        val channelId = "hdmi_sub_overlay_channel"
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "HDMI 자막 오버레이",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setContentTitle("HDMI 자막 실행 중")
            .setContentText("휴대폰 업로드 및 자막 오버레이가 활성화되어 있습니다.")
            .setSmallIcon(R.drawable.ic_app)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(2001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(2001, notification)
        }
    }

    private fun initOverlayView() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val view = TextView(this).apply {
            text = ""
            gravity = Gravity.CENTER
            setPadding(34, 16, 34, 16)
            visibility = TextView.GONE
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = style.bottomMarginPx
        }

        subtitleView = view
        layoutParams = params
        applyStyleInternal(style)
        try {
            windowManager?.addView(view, params)
        } catch (_: Exception) {
        }
    }

    fun getCurrentPositionMs(): Long {
        return if (isPlaying) {
            maxOf(0L, basePositionMs + (SystemClock.elapsedRealtime() - anchorRealtimeMs))
        } else {
            maxOf(0L, basePositionMs)
        }
    }

    fun loadAndStart(fileName: String): Boolean {
        val file = File(SubtitleStore.getSubsDir(this), SubtitleStore.sanitizeFileName(fileName))
        if (!file.exists()) return false
        val parsed = SubtitleParser.parseFile(file)
        if (parsed.isEmpty()) return false
        cues = parsed
        currentFileName = file.name
        SubtitleStore.setLastFileName(this, file.name)
        basePositionMs = 0L
        anchorRealtimeMs = SystemClock.elapsedRealtime()
        isPlaying = true
        isOverlayVisible = true
        handler.post { updateDisplayedCue() }
        OverlayController.notifyChanged()
        return true
    }

    fun togglePlayPause(): Boolean {
        if (cues.isEmpty()) return false
        if (isPlaying) {
            basePositionMs = getCurrentPositionMs()
            isPlaying = false
        } else {
            anchorRealtimeMs = SystemClock.elapsedRealtime()
            isPlaying = true
        }
        OverlayController.notifyChanged()
        return isPlaying
    }

    fun shiftByMs(deltaMs: Long) {
        val next = maxOf(0L, getCurrentPositionMs() + deltaMs)
        seekToMs(next)
    }

    fun seekToMs(targetMs: Long) {
        basePositionMs = maxOf(0L, targetMs)
        anchorRealtimeMs = SystemClock.elapsedRealtime()
        isOverlayVisible = cues.isNotEmpty()
        handler.post { updateDisplayedCue() }
        OverlayController.notifyChanged()
    }

    fun clearPlayback() {
        isPlaying = false
        isOverlayVisible = false
        lastRenderedText = ""
        handler.post {
            subtitleView?.text = ""
            subtitleView?.visibility = TextView.GONE
        }
        OverlayController.notifyChanged()
    }

    fun updateStyle(newStyle: SubtitleStyle) {
        style = newStyle
        SubtitleStore.saveStyle(this, newStyle)
        handler.post { applyStyleInternal(newStyle) }
        OverlayController.notifyChanged()
    }

    private fun resolveTypeface(s: SubtitleStyle): Typeface {
        val weight = if (s.isBold) Typeface.BOLD else Typeface.NORMAL
        if (s.fontName.isNotEmpty()) {
            val file = File(SubtitleStore.getFontsDir(this), SubtitleStore.sanitizeFileName(s.fontName))
            if (file.exists()) {
                return try {
                    val base = Typeface.createFromFile(file)
                    Typeface.create(base, weight)
                } catch (_: Exception) {
                    Typeface.create(Typeface.DEFAULT, weight)
                }
            }
        }
        return Typeface.create(Typeface.DEFAULT, weight)
    }

    private fun applyStyleInternal(s: SubtitleStyle) {
        val view = subtitleView ?: return
        view.textSize = s.fontSizeSp.coerceIn(16f, 54f)
        view.typeface = resolveTypeface(s)
        try {
            view.setTextColor(Color.parseColor(s.textColor))
        } catch (_: Exception) {
            view.setTextColor(Color.WHITE)
        }
        if (s.bgAlpha <= 5) {
            view.background = null
            view.setShadowLayer(8f, 0f, 3f, Color.BLACK)
        } else {
            val bg = GradientDrawable().apply {
                setColor(Color.argb(s.bgAlpha.coerceIn(0, 255), 0, 0, 0))
                cornerRadius = 14f
            }
            view.background = bg
            view.setShadowLayer(5f, 0f, 2f, Color.BLACK)
        }
        layoutParams?.let { lp ->
            lp.y = s.bottomMarginPx.coerceIn(12, 320)
            try {
                windowManager?.updateViewLayout(view, lp)
            } catch (_: Exception) {
            }
        }
    }

    private fun updateDisplayedCue() {
        val view = subtitleView ?: return
        if (!isOverlayVisible || cues.isEmpty()) {
            if (view.visibility != TextView.GONE) {
                view.text = ""
                view.visibility = TextView.GONE
            }
            lastRenderedText = ""
            return
        }
        val pos = getCurrentPositionMs()
        val cue = findCueAt(pos)
        val text = cue?.text ?: ""
        if (text != lastRenderedText) {
            lastRenderedText = text
            if (text.isEmpty()) {
                view.text = ""
                view.visibility = TextView.GONE
            } else {
                view.text = text
                view.visibility = TextView.VISIBLE
            }
        }
    }

    private fun findCueAt(posMs: Long): SubtitleCue? {
        val list = cues
        var lo = 0
        var hi = list.size - 1
        var candidate = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].startMs <= posMs) {
                candidate = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (candidate >= 0) {
            val c = list[candidate]
            if (posMs <= c.endMs) return c
        }
        return null
    }

    fun searchCues(query: String, limit: Int = 30): List<Pair<Int, SubtitleCue>> {
        val q = query.trim().lowercase()
        val list = cues
        if (list.isEmpty()) return emptyList()
        if (q.isEmpty()) {
            val pos = getCurrentPositionMs()
            var centerIdx = 0
            for (i in list.indices) {
                if (list[i].startMs <= pos) centerIdx = i else break
            }
            val start = maxOf(0, centerIdx - 12)
            val end = minOf(list.size, start + limit)
            return (start until end).map { it to list[it] }
        }
        val matches = mutableListOf<Pair<Int, SubtitleCue>>()
        for (i in list.indices) {
            if (list[i].text.lowercase().contains(q)) {
                matches.add(i to list[i])
                if (matches.size >= limit) break
            }
        }
        return matches
    }
}
