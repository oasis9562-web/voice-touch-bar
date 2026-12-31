package com.voicetouch.bar

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvServiceStatus: TextView
    private lateinit var tvEngineStatus: TextView
    private lateinit var tvKeyboardStatus: TextView
    private lateinit var btnToggleOverlay: Button
    private lateinit var btnPermAudio: Button
    private lateinit var btnPermOverlay: Button
    private lateinit var btnPermAccessibility: Button
    private lateinit var btnSelectKeyboard: Button
    private lateinit var tvMarginLabel: TextView
    private lateinit var seekBarBottomMargin: SeekBar

    private lateinit var speechManager: PrioritySpeechManager

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        speechManager = PrioritySpeechManager(this)

        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        tvEngineStatus = findViewById(R.id.tvEngineStatus)
        tvKeyboardStatus = findViewById(R.id.tvKeyboardStatus)
        btnToggleOverlay = findViewById(R.id.btnToggleOverlay)
        btnPermAudio = findViewById(R.id.btnPermAudio)
        btnPermOverlay = findViewById(R.id.btnPermOverlay)
        btnPermAccessibility = findViewById(R.id.btnPermAccessibility)
        btnSelectKeyboard = findViewById(R.id.btnSelectKeyboard)
        tvMarginLabel = findViewById(R.id.tvMarginLabel)
        seekBarBottomMargin = findViewById(R.id.seekBarBottomMargin)

        val savedMargin = VoiceOverlayService.getSavedBottomMarginDp(this)
        seekBarBottomMargin.progress = savedMargin
        tvMarginLabel.text = "하단 바 위치 높이 (네비게이션 바 위로 조정): ${savedMargin}dp"

        seekBarBottomMargin.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvMarginLabel.text = "하단 바 위치 높이 (네비게이션 바 위로 조정): ${progress}dp"
                VoiceOverlayService.saveBottomMarginDp(this@MainActivity, progress)
                if (VoiceOverlayService.isRunning) {
                    val intent = Intent(this@MainActivity, VoiceOverlayService::class.java).apply {
                        action = VoiceOverlayService.ACTION_UPDATE_MARGIN
                        putExtra(VoiceOverlayService.EXTRA_BOTTOM_MARGIN_DP, progress)
                    }
                    startService(intent)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnPermAudio.setOnClickListener {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            requestPermissionsLauncher.launch(perms.toTypedArray())
        }

        btnPermOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnPermAccessibility.setOnClickListener {
            Toast.makeText(
                this,
                "'설치된 앱' → '원터치 음성바 입력 도우미'를 켜 주세요.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnSelectKeyboard.setOnClickListener {
            KeyboardHelper.showKeyboardPicker(this)
        }

        btnToggleOverlay.setOnClickListener {
            if (VoiceOverlayService.isRunning) {
                stopService(Intent(this, VoiceOverlayService::class.java))
                tvServiceStatus.postDelayed({ refreshUi() }, 200L)
            } else {
                startOverlayIfReady()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        speechManager.release()
    }

    private fun startOverlayIfReady() {
        if (!hasAudioPermission()) {
            Toast.makeText(this, "먼저 1번 마이크 권한을 허용해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "먼저 2번 '다른 앱 위에 표시' 권한을 허용해 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!VoiceAccessibilityService.isServiceRunning()) {
            Toast.makeText(
                this,
                "3번 접근성 서비스를 켜야 입력창 자동 삽입과 커서 기억이 동작합니다.",
                Toast.LENGTH_LONG
            ).show()
        }

        val intent = Intent(this, VoiceOverlayService::class.java).apply {
            action = VoiceOverlayService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        tvServiceStatus.postDelayed({ refreshUi() }, 250L)
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun refreshUi() {
        val audioOk = hasAudioPermission()
        val overlayOk = Settings.canDrawOverlays(this)
        val a11yOk = VoiceAccessibilityService.isServiceRunning()
        val running = VoiceOverlayService.isRunning

        btnPermAudio.text = if (audioOk) "✅ 1. 마이크 권한 허용됨" else "❌ 1. 마이크 권한 허용"
        btnPermOverlay.text = if (overlayOk) "✅ 2. 다른 앱 위에 표시 허용됨" else "❌ 2. 다른 앱 위에 표시 권한 허용"
        btnPermAccessibility.text = if (a11yOk) "✅ 3. 접근성 서비스 활성화됨" else "❌ 3. 접근성 서비스 활성화 (커서 기억·입력)"

        tvServiceStatus.text = if (running) "하단 음성바 상태: 실행 중 ✅" else "하단 음성바 상태: 중지됨"
        btnToggleOverlay.text = if (running) "하단 음성바 중지" else "하단 음성바 시작"

        speechManager.refreshEngines()
        tvEngineStatus.text = "음성 인식: ${speechManager.getDetectedSummary()}"

        val kb = KeyboardHelper.inspectKeyboards(this)
        val kbBadge = if (kb.isRecommendedActive) "✅" else "⚠️"
        tvKeyboardStatus.text = "$kbBadge 현재 키보드: ${kb.activeLabel} (권장: ${kb.recommendedLabel})"
    }
}
