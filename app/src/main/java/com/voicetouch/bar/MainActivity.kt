package com.voicetouch.bar

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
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
    private lateinit var btnSelectEngine: Button
    private lateinit var btnSelectKeyboard: Button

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
        btnSelectEngine = findViewById(R.id.btnSelectEngine)
        btnSelectKeyboard = findViewById(R.id.btnSelectKeyboard)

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

        btnSelectEngine.setOnClickListener {
            val nextMode = when (PrioritySpeechManager.getEngineMode(this)) {
                PrioritySpeechManager.ENGINE_MODE_AUTO -> PrioritySpeechManager.ENGINE_MODE_SAMSUNG
                PrioritySpeechManager.ENGINE_MODE_SAMSUNG -> PrioritySpeechManager.ENGINE_MODE_GOOGLE
                else -> PrioritySpeechManager.ENGINE_MODE_AUTO
            }
            PrioritySpeechManager.setEngineMode(this, nextMode)
            if (VoiceOverlayService.isRunning) {
                val intent = Intent(this, VoiceOverlayService::class.java).apply {
                    action = VoiceOverlayService.ACTION_RELOAD_ENGINE
                }
                startService(intent)
            }
            refreshUi()
            Toast.makeText(
                this,
                "음성 엔진: ${PrioritySpeechManager.getEngineModeLabel(nextMode)}",
                Toast.LENGTH_SHORT
            ).show()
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
                "3번 접근성 서비스를 켜야 입력창 자동 입력이 동작합니다.",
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
        btnPermAccessibility.text = if (a11yOk) "✅ 3. 접근성 서비스 활성화됨" else "❌ 3. 접근성 서비스 활성화 (자동 입력)"

        tvServiceStatus.text = if (running) "플로팅 음성 버튼 상태: 실행 중 ✅" else "플로팅 음성 버튼 상태: 중지됨"
        btnToggleOverlay.text = if (running) "플로팅 음성 버튼 중지" else "플로팅 음성 버튼 시작"

        val mode = PrioritySpeechManager.getEngineMode(this)
        btnSelectEngine.text = "4. 음성 엔진 전환: ${PrioritySpeechManager.getEngineModeLabel(mode)}"

        speechManager.refreshEngines()
        tvEngineStatus.text = "음성 인식: ${speechManager.getDetectedSummary()}"

        val kb = KeyboardHelper.inspectKeyboards(this)
        val kbBadge = if (kb.isRecommendedActive) "✅" else "⚠️"
        tvKeyboardStatus.text = "$kbBadge 현재 키보드: ${kb.activeLabel} (권장: ${kb.recommendedLabel})"
    }
}
