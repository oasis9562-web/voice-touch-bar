package com.voicetouch.bar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlin.math.abs

/**
 * Foreground service using a lightweight FLOATING MIC BUTTON + WAVEFORM HUD architecture:
 * 1. floatingMicButton: Compact 48dp semi-transparent circular mic button docked on the screen edge.
 *    - Zero idle background accessibility tree scanning (ultra-low CPU/battery on low-end phones).
 *    - Press & hold (>= 110ms stationary) -> immediately opens Waveform HUD & starts recording.
 *    - Swipe up while recording -> cancels cleanly.
 *    - Quick drag (> 12dp before hold triggers) -> repositions button & snaps to nearest edge.
 *    - Release after speaking -> inserts text into the active/detected input box & opens
 *      Samsung/Google Keyboard (or copies to clipboard if the screen has no input box).
 * 2. waveformHudView: Non-touchable floating waveform panel shown ONLY while holding & speaking.
 */
class VoiceOverlayService : Service() {

    companion object {
        private const val TAG = "VoiceOverlayService"
        private const val CHANNEL_ID = "voicetouch_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "voicetouch_prefs"
        private const val KEY_BTN_SIDE_RIGHT = "btn_side_right"
        private const val KEY_BTN_Y_RATIO = "btn_y_ratio"

        const val ACTION_START = "com.voicetouch.bar.ACTION_START"
        const val ACTION_STOP = "com.voicetouch.bar.ACTION_STOP"
        const val ACTION_RELOAD_ENGINE = "com.voicetouch.bar.ACTION_RELOAD_ENGINE"

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private lateinit var windowManager: WindowManager
    private lateinit var speechManager: PrioritySpeechManager
    private val mainHandler = Handler(Looper.getMainLooper())

    // Window 1: Compact draggable circular floating mic button
    private var floatingBtnView: ImageView? = null
    private var floatingBtnParams: WindowManager.LayoutParams? = null

    // Window 2: Non-touchable waveform HUD shown ONLY while holding & recording
    private var waveformHudView: View? = null
    private var waveformHudParams: WindowManager.LayoutParams? = null
    private var waveformPanel: LinearLayout? = null
    private var waveformView: WaveformView? = null
    private var tvRecordingStatus: TextView? = null
    private var tvElapsedTimer: TextView? = null
    private var tvPartialTranscript: TextView? = null
    private var tvSwipeCancelHint: TextView? = null

    private var isHoldingForVoice = false
    private var isDraggingButton = false
    private var isCancelZone = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startParamX = 0
    private var startParamY = 0
    private var recordingStartMs = 0L

    private val holdTriggerDelayMs = 110L
    private val cancelSwipeThresholdDp = 90f
    private val dragSlopDp = 12f
    private val buttonSizeDp = 48

    private val startHoldRunnable = Runnable {
        if (!isDraggingButton) {
            beginVoiceRecording()
        }
    }

    private val elapsedTimerRunnable = object : Runnable {
        override fun run() {
            if (!isHoldingForVoice) return
            val elapsedSec = ((System.currentTimeMillis() - recordingStartMs) / 1000L).coerceAtLeast(0L)
            val mins = elapsedSec / 60L
            val secs = elapsedSec % 60L
            tvElapsedTimer?.text = String.format("%02d:%02d", mins, secs)
            mainHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        VoiceAccessibilityService.autoScanEnabled = false
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        speechManager = PrioritySpeechManager(this)
        speechManager.preWarm()

        startForegroundSafely()
        attachWindows()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_ENGINE -> {
                speechManager.reloadEnginePreference()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        speechManager.release()
        detachWindows()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafely() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "원터치 음성바 실행 알림",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "작은 플로팅 마이크 버튼을 꾹 눌러 어디서나 음성 입력합니다."
            }
            nm.createNotificationChannel(channel)
        }

        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, VoiceOverlayService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_voice)
            .setContentTitle("원터치 음성 버튼 활성화됨")
            .setContentText("작은 마이크 버튼을 꾹 누르고 말하세요. 드래그로 위치를 옮길 수 있습니다.")
            .setContentIntent(openPending)
            .addAction(0, "중지", stopPending)
            .setOngoing(true)
            .build()

        val hasMicPerm = androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (hasMicPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPerm) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachWindows() {
        val dm = resources.displayMetrics
        val btnSizePx = dpToPx(buttonSizeDp)
        val edgeMarginPx = dpToPx(6)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dockRight = prefs.getBoolean(KEY_BTN_SIDE_RIGHT, true)
        val savedYRatio = prefs.getFloat(KEY_BTN_Y_RATIO, 0.62f).coerceIn(0.12f, 0.85f)

        // 1. Compact draggable circular floating mic button
        val btn = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_voice)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dpToPx(11)
            setPadding(pad, pad, pad, pad)
            setBackgroundResource(R.drawable.bg_floating_mic_idle)
            alpha = 0.80f
            elevation = dpToPx(4).toFloat()
            contentDescription = "원터치 음성 입력 버튼"
        }
        floatingBtnView = btn

        val btnParams = WindowManager.LayoutParams(
            btnSizePx,
            btnSizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (dockRight) dm.widthPixels - btnSizePx - edgeMarginPx else edgeMarginPx
            y = (dm.heightPixels * savedYRatio).toInt()
                .coerceIn(dpToPx(64), dm.heightPixels - btnSizePx - dpToPx(72))
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        floatingBtnParams = btnParams
        btn.setOnTouchListener { _, event ->
            handleFloatingButtonTouch(event)
            true
        }

        // 2. Non-touchable Waveform HUD window
        val hud = LayoutInflater.from(this).inflate(R.layout.overlay_waveform_hud, null)
        waveformHudView = hud
        waveformPanel = hud.findViewById(R.id.waveformPanel)
        waveformView = hud.findViewById(R.id.waveformView)
        tvRecordingStatus = hud.findViewById(R.id.tvRecordingStatus)
        tvElapsedTimer = hud.findViewById(R.id.tvElapsedTimer)
        tvPartialTranscript = hud.findViewById(R.id.tvPartialTranscript)
        tvSwipeCancelHint = hud.findViewById(R.id.tvSwipeCancelHint)

        val hudParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dpToPx(76)
            windowAnimations = 0
        }
        waveformHudParams = hudParams
        hud.visibility = View.GONE

        try {
            windowManager.addView(btn, btnParams)
            windowManager.addView(hud, hudParams)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay windows: ${e.message}")
            Toast.makeText(this, "오버레이 권한을 확인해 주세요.", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
    }

    private fun detachWindows() {
        floatingBtnView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        waveformHudView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        floatingBtnView = null
        floatingBtnParams = null
        waveformHudView = null
        waveformHudParams = null
    }

    private fun handleFloatingButtonTouch(event: MotionEvent) {
        val btn = floatingBtnView ?: return
        val params = floatingBtnParams ?: return
        val dragSlopPx = dpToPx(dragSlopDp.toInt())

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                startParamX = params.x
                startParamY = params.y
                isHoldingForVoice = false
                isDraggingButton = false
                isCancelZone = false
                btn.alpha = 1.0f
                speechManager.preWarm()
                mainHandler.removeCallbacks(startHoldRunnable)
                mainHandler.postDelayed(startHoldRunnable, holdTriggerDelayMs)
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY

                if (isHoldingForVoice) {
                    val dragUpPx = downRawY - event.rawY
                    val nowCancel = dragUpPx > dpToPx(cancelSwipeThresholdDp.toInt())
                    if (nowCancel != isCancelZone) {
                        isCancelZone = nowCancel
                        updateCancelVisuals(nowCancel)
                    }
                    return
                }

                if (!isDraggingButton && (abs(dx) > dragSlopPx || abs(dy) > dragSlopPx)) {
                    isDraggingButton = true
                    mainHandler.removeCallbacks(startHoldRunnable)
                }

                if (isDraggingButton) {
                    val dm = resources.displayMetrics
                    val btnSizePx = params.width
                    params.x = (startParamX + dx.toInt()).coerceIn(0, dm.widthPixels - btnSizePx)
                    params.y = (startParamY + dy.toInt()).coerceIn(dpToPx(40), dm.heightPixels - btnSizePx - dpToPx(48))
                    try {
                        windowManager.updateViewLayout(btn, params)
                    } catch (_: Exception) {
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(startHoldRunnable)

                if (isDraggingButton) {
                    isDraggingButton = false
                    snapButtonToNearestEdge(btn, params)
                    btn.alpha = 0.80f
                    return
                }

                if (!isHoldingForVoice) {
                    btn.alpha = 0.80f
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        Toast.makeText(
                            this,
                            "꾹 누르고 말하기 · 드래그로 위치 이동",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return
                }

                // Was actively holding & recording
                if (isCancelZone || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    speechManager.cancel()
                    VoiceAccessibilityService.instance?.cancelLiveDictation()
                    hideWaveformHud()
                    vibrateShort(15L)
                } else {
                    tvRecordingStatus?.text = "입력 중..."
                    tvSwipeCancelHint?.visibility = View.INVISIBLE
                    speechManager.stopAndCommit()
                }
            }
        }
    }

    private fun snapButtonToNearestEdge(btn: View, params: WindowManager.LayoutParams) {
        val dm = resources.displayMetrics
        val btnSizePx = params.width
        val edgeMarginPx = dpToPx(6)
        val centerX = params.x + btnSizePx / 2
        val dockRight = centerX >= dm.widthPixels / 2

        params.x = if (dockRight) dm.widthPixels - btnSizePx - edgeMarginPx else edgeMarginPx
        params.y = params.y.coerceIn(dpToPx(56), dm.heightPixels - btnSizePx - dpToPx(64))
        try {
            windowManager.updateViewLayout(btn, params)
        } catch (_: Exception) {
        }

        val yRatio = params.y.toFloat() / dm.heightPixels.coerceAtLeast(1)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BTN_SIDE_RIGHT, dockRight)
            .putFloat(KEY_BTN_Y_RATIO, yRatio)
            .apply()
    }

    private fun beginVoiceRecording() {
        isHoldingForVoice = true
        isCancelZone = false
        vibrateShort(25L)

        floatingBtnView?.apply {
            setBackgroundResource(R.drawable.bg_floating_mic_active)
            alpha = 1.0f
            scaleX = 1.12f
            scaleY = 1.12f
        }

        val hud = waveformHudView
        val hudParams = waveformHudParams
        if (hud != null && hudParams != null) {
            val screenHeight = resources.displayMetrics.heightPixels
            val btnY = floatingBtnParams?.y ?: (screenHeight / 2)
            // Keep waveform HUD away from the user's thumb
            if (btnY < screenHeight / 3) {
                hudParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                hudParams.y = dpToPx(96)
            } else {
                hudParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                hudParams.y = dpToPx(76)
            }
            hud.visibility = View.VISIBLE
            try {
                windowManager.updateViewLayout(hud, hudParams)
            } catch (_: Exception) {
            }
        }

        waveformPanel?.setBackgroundResource(R.drawable.bg_voice_bar_active)
        val engineTag = when {
            speechManager.getCurrentEngineLabel().contains("삼성") -> "삼성 음성"
            speechManager.getCurrentEngineLabel().contains("Google") -> "Google 음성"
            else -> "음성 입력"
        }
        tvRecordingStatus?.text = "[$engineTag] 듣고 있어요... 손을 떼면 입력됩니다"
        tvElapsedTimer?.text = "00:00"
        tvElapsedTimer?.setTextColor(Color.parseColor("#38BDF8"))
        tvPartialTranscript?.text = "말씀하세요..."
        tvSwipeCancelHint?.visibility = View.VISIBLE
        tvSwipeCancelHint?.text = "↑ 위로 밀면 취소"
        waveformView?.setCancelMode(false)
        waveformView?.startAnimation()

        recordingStartMs = System.currentTimeMillis()
        mainHandler.removeCallbacks(elapsedTimerRunnable)
        mainHandler.postDelayed(elapsedTimerRunnable, 500L)

        // On-demand single snapshot of current EditText for live streaming (0 idle overhead!)
        VoiceAccessibilityService.instance?.beginLiveDictation()

        speechManager.startListening(object : PrioritySpeechManager.Listener {
            override fun onReady() {}

            override fun onRmsChanged(rmsdB: Float) {
                mainHandler.post {
                    waveformView?.pushRmsDb(rmsdB)
                }
            }

            override fun onPartialText(text: String) {
                mainHandler.post {
                    tvPartialTranscript?.text = text
                    if (!isCancelZone) {
                        VoiceAccessibilityService.instance?.updateLiveDictation(text)
                    }
                }
            }

            override fun onFinalText(text: String) {
                mainHandler.post {
                    hideWaveformHud()
                    val a11y = VoiceAccessibilityService.instance
                    if (a11y != null) {
                        val ok = a11y.insertTextAndShowKeyboard(text)
                        if (!ok) {
                            copyToClipboardFallback(text)
                            Toast.makeText(
                                this@VoiceOverlayService,
                                "입력창이 없어 클립보드에 복사되었습니다.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else {
                        copyToClipboardFallback(text)
                        Toast.makeText(
                            this@VoiceOverlayService,
                            "클립보드에 복사됨 (접근성 켜면 자동 입력)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }

            override fun onError(message: String) {
                mainHandler.post {
                    VoiceAccessibilityService.instance?.cancelLiveDictation()
                    hideWaveformHud()
                    Toast.makeText(this@VoiceOverlayService, message, Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    private fun copyToClipboardFallback(text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("voicetouch", text))
        } catch (_: Exception) {
        }
    }

    private fun updateCancelVisuals(cancel: Boolean) {
        vibrateShort(15L)
        waveformView?.setCancelMode(cancel)
        if (cancel) {
            floatingBtnView?.setBackgroundResource(R.drawable.bg_floating_mic_cancel)
            waveformPanel?.setBackgroundResource(R.drawable.bg_voice_bar_cancel)
            tvRecordingStatus?.text = "손을 떼면 녹음이 취소됩니다"
            tvElapsedTimer?.setTextColor(Color.parseColor("#FCA5A5"))
            tvSwipeCancelHint?.text = "취소 영역"
        } else {
            floatingBtnView?.setBackgroundResource(R.drawable.bg_floating_mic_active)
            waveformPanel?.setBackgroundResource(R.drawable.bg_voice_bar_active)
            tvRecordingStatus?.text = "듣고 있어요... 손을 떼면 입력됩니다"
            tvElapsedTimer?.setTextColor(Color.parseColor("#38BDF8"))
            tvSwipeCancelHint?.text = "↑ 위로 밀면 취소"
        }
    }

    private fun hideWaveformHud() {
        isHoldingForVoice = false
        isCancelZone = false
        mainHandler.removeCallbacks(elapsedTimerRunnable)
        waveformView?.stopAnimation()
        waveformHudView?.visibility = View.GONE
        floatingBtnView?.apply {
            setBackgroundResource(R.drawable.bg_floating_mic_idle)
            alpha = 0.80f
            scaleX = 1.0f
            scaleY = 1.0f
        }
    }

    private fun vibrateShort(durationMs: Long) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(
                    VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(durationMs)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }
}
