package com.personal.tclsuboverlay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var urlText: TextView
    private lateinit var statusText: TextView
    private lateinit var storageText: TextView
    private lateinit var btnResume: Button
    private lateinit var libraryContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(48, 36, 48, 36)
        }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 32, 0)
        }

        val title = TextView(this).apply {
            text = "HDMI 자막 v2.3"
            textSize = 28f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }

        val hint = TextView(this).apply {
            text = "휴대폰 브라우저에서 아래 주소로 접속하면\n자막·폰트 업로드 및 싱크 조절을 할 수 있어요"
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, 12)
        }

        urlText = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.parseColor("#FDE047"))
            setPadding(0, 0, 0, 12)
        }

        statusText = TextView(this).apply {
            textSize = 15f
            setPadding(0, 0, 0, 6)
        }

        storageText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, 0, 0, 16)
        }

        val btnPerm = makeButton("1. 다른 앱 위에 표시 권한 열기") { openOverlayPermission() }
        val btnStorage = makeButton("2. 자막 영구 보관 권한 열기") { openStoragePermission() }
        btnResume = makeButton("이어보기") {
            val last = SubtitleStore.getLastFileName(this) ?: return@makeButton
            if (!Settings.canDrawOverlays(this)) {
                openOverlayPermission()
                return@makeButton
            }
            val pos = SubtitleStore.getSavedPositionMs(this, last)
            OverlayController.startServiceAndPlay(this, last, pos)
            Toast.makeText(
                this,
                "$last (${SubtitleParser.formatMs(pos)})부터 이어봅니다!",
                Toast.LENGTH_LONG
            ).show()
        }
        val btnToggle = makeButton("자막 재생 / 일시정지") {
            val playing = OverlayController.instance?.togglePlayPause() ?: false
            Toast.makeText(
                this,
                if (playing) "자막을 재생합니다" else "자막을 일시정지했습니다",
                Toast.LENGTH_SHORT
            ).show()
            refreshUi()
        }
        val btnStop = makeButton("자막 끄기") {
            OverlayController.stopOverlay(this)
            Toast.makeText(this, "자막을 껐습니다", Toast.LENGTH_SHORT).show()
            refreshUi()
        }
        val btnRefresh = makeButton("목록 새로고침") { refreshUi() }

        left.addView(title)
        left.addView(hint)
        left.addView(urlText)
        left.addView(statusText)
        left.addView(storageText)
        left.addView(btnPerm, leftBtnParams())
        left.addView(btnStorage, leftBtnParams())
        left.addView(btnResume, leftBtnParams())
        left.addView(btnToggle, leftBtnParams())
        left.addView(btnStop, leftBtnParams())
        left.addView(btnRefresh, leftBtnParams())

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val libTitle = TextView(this).apply {
            text = "TV 자막 보관함 (리모컨으로 바로 재생)"
            textSize = 20f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, 6, 0, 14)
        }

        val scroll = ScrollView(this)
        libraryContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(libraryContainer)
        right.addView(libTitle)
        right.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f))
        root.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.2f))

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (Settings.canDrawOverlays(this)) {
            OverlayController.ensureServerStarted(this)
        }
        OverlayController.onStateChanged = { refreshUi() }
        refreshUi()
    }

    override fun onPause() {
        OverlayController.onStateChanged = null
        super.onPause()
    }

    private fun refreshUi() {
        val ip = LocalWebServer.getLocalIpAddress(this)
        urlText.text = "http://$ip:8080"

        val granted = Settings.canDrawOverlays(this)
        val svc = OverlayController.instance
        if (!granted) {
            statusText.text = "상태: '다른 앱 위에 표시' 권한을 허용해 주세요"
            statusText.setTextColor(Color.parseColor("#FCD34D"))
        } else if (svc?.currentFileName != null && svc.isOverlayVisible) {
            val stateLabel = if (svc.isPlaying) "재생 중" else "일시정지"
            statusText.text = "현재: ${svc.currentFileName} ($stateLabel)"
            statusText.setTextColor(Color.parseColor("#6EE7B7"))
        } else {
            statusText.text = "상태: 준비 완료 (휴대폰으로 자막을 올리세요)"
            statusText.setTextColor(Color.parseColor("#6EE7B7"))
        }

        storageText.text = SubtitleStore.getStorageLabel(this)

        val lastFile = SubtitleStore.getLastFileName(this)
        val lastPos = if (lastFile != null) SubtitleStore.getSavedPositionMs(this, lastFile) else 0L
        if (lastFile != null && lastPos >= 3000L) {
            btnResume.visibility = Button.VISIBLE
            btnResume.text = "이어보기 (${SubtitleParser.formatMs(lastPos)})"
        } else {
            btnResume.visibility = Button.GONE
        }

        libraryContainer.removeAllViews()
        val files = SubtitleStore.listFiles(this)
        if (files.isEmpty()) {
            val empty = TextView(this).apply {
                text = "아직 저장된 자막이 없습니다.\n휴대폰 브라우저에서 http://$ip:8080 에 접속해\n.srt / .smi / .vtt 파일을 올려주세요."
                textSize = 16f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(16, 20, 16, 20)
            }
            libraryContainer.addView(empty)
        } else {
            for (file in files) {
                val savedPos = SubtitleStore.getSavedPositionMs(this, file.name)
                val label = if (savedPos >= 3000L) "${file.name}  [${SubtitleParser.formatMs(savedPos)}]" else file.name
                val btn = makeButton(label) {
                    if (!Settings.canDrawOverlays(this)) {
                        openOverlayPermission()
                        return@makeButton
                    }
                    OverlayController.startServiceAndPlay(this, file.name)
                    Toast.makeText(
                        this,
                        "${file.name} 자막을 켰습니다. 이제 HDMI로 이동하세요!",
                        Toast.LENGTH_LONG
                    ).show()
                }.apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    textSize = 16f
                }
                libraryContainer.addView(btn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 12 })
            }
        }
    }

    private fun openOverlayPermission() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "설정에서 권한 화면을 열 수 없습니다.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openStoragePermission() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else {
                requestPermissions(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ),
                    3001
                )
            }
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "이 TV에서 저장 권한 화면을 열 수 없으면 내부 보관 모드로 계속 사용됩니다.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 16f
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = false
            setBackgroundResource(R.drawable.btn_bg)
            setTextColor(Color.WHITE)
            setPadding(26, 16, 26, 16)
            setOnClickListener { onClick() }
        }
    }

    private fun leftBtnParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 10 }
    }
}
