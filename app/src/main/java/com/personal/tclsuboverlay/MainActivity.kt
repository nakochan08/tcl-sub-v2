package com.personal.tclsuboverlay

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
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
    private lateinit var libraryContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(52, 40, 52, 40)
        }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 36, 0)
        }

        val title = TextView(this).apply {
            text = "HDMI 자막"
            textSize = 30f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 10)
        }

        val hint = TextView(this).apply {
            text = "휴대폰 브라우저에서 아래 주소로 접속하면\n자막 업로드 · 리모컨 싱크 조절을 할 수 있어요"
            textSize = 15f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, 14)
        }

        urlText = TextView(this).apply {
            textSize = 24f
            setTextColor(Color.parseColor("#FDE047"))
            setPadding(0, 0, 0, 18)
        }

        statusText = TextView(this).apply {
            textSize = 16f
            setPadding(0, 0, 0, 22)
        }

        val btnPerm = makeButton("권한 설정 열기") { openOverlayPermission() }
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
        left.addView(btnPerm, leftBtnParams())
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
            statusText.text = "상태: '다른 앱 위에 표시' 권한을 먼저 허용해 주세요"
            statusText.setTextColor(Color.parseColor("#FCD34D"))
        } else if (svc?.currentFileName != null && svc.isOverlayVisible) {
            val stateLabel = if (svc.isPlaying) "재생 중" else "일시정지"
            statusText.text = "현재: ${svc.currentFileName} ($stateLabel)"
            statusText.setTextColor(Color.parseColor("#6EE7B7"))
        } else {
            statusText.text = "상태: 준비 완료 (휴대폰으로 자막을 올리세요)"
            statusText.setTextColor(Color.parseColor("#6EE7B7"))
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
                val btn = makeButton(file.name) {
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
            Toast.makeText(
                this,
                "설정에서 권한 화면을 열 수 없습니다.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 17f
            isAllCaps = false
            isFocusable = true
            isFocusableInTouchMode = false
            setBackgroundResource(R.drawable.btn_bg)
            setTextColor(Color.WHITE)
            setPadding(30, 20, 30, 20)
            setOnClickListener { onClick() }
        }
    }

    private fun leftBtnParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 12 }
    }
}
