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
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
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

    fun startServiceAndPlay(context: Context, fileName: String, startMs: Long = 0L) {
        val intent = Intent(context, OverlayService::class.java).apply {
            action = OverlayService.ACTION_PLAY_FILE
            putExtra(OverlayService.EXTRA_FILE_NAME, fileName)
            putExtra(OverlayService.EXTRA_START_MS, startMs)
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
        const val EXTRA_START_MS = "start_ms"
    }

    private var windowManager: WindowManager? = null
    private var containerView: FrameLayout? = null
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

    private var lastAutoSaveRealtimeMs: Long = 0L
    private var lastAppliedSp: Float = -1f

    private val tickRunnable = object : Runnable {
        override fun run() {
            updateDisplayedCue()
            if (isPlaying && currentFileName != null) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastAutoSaveRealtimeMs >= 5000L) {
                    lastAutoSaveRealtimeMs = now
                    persistCurrentPosition()
                }
            }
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
                val startMs = intent.getLongExtra(EXTRA_START_MS, 0L)
                loadAndStart(fileName, startMs)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        persistCurrentPosition()
        handler.removeCallbacks(tickRunnable)
        OverlayController.webServer?.stop()
        OverlayController.webServer = null
        OverlayController.instance = null
        containerView?.let { v ->
            try {
                windowManager?.removeView(v)
            } catch (_: Exception) {
            }
        }
        containerView = null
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

        val container = FrameLayout(this)

        val view = TextView(this).apply {
            text = ""
            gravity = Gravity.CENTER
            setPadding(32, 14, 32, 14)
            includeFontPadding = false
            maxLines = 2
            visibility = TextView.INVISIBLE
        }

        val childParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        container.addView(view, childParams)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // Fixed overlay window height prevents Android TV WindowManager relayout jump-up on cue changes
        val fixedHeightPx = maxOf((resources.displayMetrics.heightPixels * 0.48f).toInt(), 520)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            fixedHeightPx,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 0
            windowAnimations = 0
        }

        containerView = container
        subtitleView = view
        layoutParams = params
        applyStyleInternal(style)
        try {
            windowManager?.addView(container, params)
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

    private fun persistCurrentPosition() {
        val name = currentFileName ?: return
        if (cues.isEmpty()) return
        SubtitleStore.savePlaybackState(this, name, getCurrentPositionMs())
    }

    fun resumeLast(): Boolean {
        val last = SubtitleStore.getLastFileName(this) ?: return false
        val savedPos = SubtitleStore.getSavedPositionMs(this, last)
        return loadAndStart(last, savedPos)
    }

    fun loadAndStart(fileName: String, startMs: Long = 0L): Boolean {
        val file = File(SubtitleStore.getSubsDir(this), SubtitleStore.sanitizeFileName(fileName))
        if (!file.exists()) return false
        val parsed = SubtitleParser.parseFile(file)
        if (parsed.isEmpty()) return false
        cues = parsed
        currentFileName = file.name
        basePositionMs = maxOf(0L, startMs)
        anchorRealtimeMs = SystemClock.elapsedRealtime()
        lastAutoSaveRealtimeMs = anchorRealtimeMs
        SubtitleStore.savePlaybackState(this, file.name, basePositionMs)
        isPlaying = true
        isOverlayVisible = true
        lastRenderedText = ""
        handler.post { updateDisplayedCue() }
        OverlayController.notifyChanged()
        return true
    }

    fun togglePlayPause(): Boolean {
        if (cues.isEmpty()) return false
        if (isPlaying) {
            basePositionMs = getCurrentPositionMs()
            isPlaying = false
            persistCurrentPosition()
        } else {
            anchorRealtimeMs = SystemClock.elapsedRealtime()
            lastAutoSaveRealtimeMs = anchorRealtimeMs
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
        lastAutoSaveRealtimeMs = anchorRealtimeMs
        persistCurrentPosition()
        isOverlayVisible = cues.isNotEmpty()
        handler.post { updateDisplayedCue() }
        OverlayController.notifyChanged()
    }

    fun clearPlayback() {
        persistCurrentPosition()
        isPlaying = false
        isOverlayVisible = false
        lastRenderedText = ""
        handler.post {
            subtitleView?.text = ""
            subtitleView?.visibility = TextView.INVISIBLE
        }
        OverlayController.notifyChanged()
    }

    fun updateStyle(newStyle: SubtitleStyle) {
        style = newStyle
        SubtitleStore.saveStyle(this, newStyle)
        handler.post {
            applyStyleInternal(newStyle)
            applyFittedTextSize(lastRenderedText)
        }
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
        val container = containerView ?: return
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, s.fontSizeSp.coerceIn(16f, 54f))
        view.typeface = resolveTypeface(s)
        val alpha = s.textAlpha.coerceIn(102, 255)
        try {
            val rgb = Color.parseColor(s.textColor)
            view.setTextColor(Color.argb(alpha, Color.red(rgb), Color.green(rgb), Color.blue(rgb)))
        } catch (_: Exception) {
            view.setTextColor(Color.argb(alpha, 255, 255, 255))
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
        container.setPadding(0, 0, 0, s.bottomMarginPx.coerceIn(12, 320))
        lastAppliedSp = s.fontSizeSp.coerceIn(16f, 54f)
    }

    // Auto-scales only the current cue slightly if a single line is wider than 92% of the TV screen
    private fun applyFittedTextSize(text: String) {
        val view = subtitleView ?: return
        val targetSp = style.fontSizeSp.coerceIn(16f, 54f)
        var finalSp = targetSp
        if (text.isNotEmpty()) {
            val screenWidthPx = resources.displayMetrics.widthPixels
            val maxTextWidthPx = (screenWidthPx * 0.92f) - view.paddingLeft - view.paddingRight
            if (maxTextWidthPx > 100f) {
                val basePaint = android.graphics.Paint(view.paint)
                basePaint.textSize = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    targetSp,
                    resources.displayMetrics
                )
                val lines = text.split("\n")
                var maxLineWidth = 0f
                for (ln in lines) {
                    val w = basePaint.measureText(ln)
                    if (w > maxLineWidth) maxLineWidth = w
                }
                if (maxLineWidth > maxTextWidthPx) {
                    val scale = (maxTextWidthPx / maxLineWidth).coerceIn(0.65f, 1f)
                    finalSp = targetSp * scale
                }
            }
        }
        if (kotlin.math.abs(finalSp - lastAppliedSp) > 0.25f) {
            lastAppliedSp = finalSp
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, finalSp)
        }
    }

    private fun updateDisplayedCue() {
        val view = subtitleView ?: return
        if (!isOverlayVisible || cues.isEmpty()) {
            if (view.visibility != TextView.INVISIBLE) {
                view.visibility = TextView.INVISIBLE
                view.text = ""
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
                view.visibility = TextView.INVISIBLE
                view.text = ""
            } else {
                applyFittedTextSize(text)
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
