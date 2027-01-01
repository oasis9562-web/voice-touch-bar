package com.voicetouch.bar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * Foreground service using a TWO-WINDOW invisible-anchor architecture:
 * 1. touchAnchorView: Completely invisible (transparent) overlay placed pixel-for-pixel
 *    directly over the underlying app's actual input box (e.g. KakaoTalk's "메시지 입력").
 *    - Hidden whenever the keyboard is open or no input box is on screen.
 *    - Press & hold (>= 120ms) -> shows waveform HUD right above the input box & starts recording.
 *    - Quick tap (< 120ms) -> passes straight through to open Samsung/Google Keyboard normally.
 * 2. waveformHudView: Non-touchable floating waveform panel shown ONLY while holding & speaking.
 */
class VoiceOverlayService : Service() {

    companion object {
        private const val TAG = "VoiceOverlayService"
        private const val CHANNEL_ID = "voicetouch_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "voicetouch_prefs"
        private const val KEY_DEBUG_OUTLINE = "debug_outline"

        const val ACTION_START = "com.voicetouch.bar.ACTION_START"
        const val ACTION_STOP = "com.voicetouch.bar.ACTION_STOP"
        const val ACTION_UPDATE_DEBUG_OUTLINE = "com.voicetouch.bar.ACTION_UPDATE_DEBUG_OUTLINE"
        const val EXTRA_DEBUG_OUTLINE = "extra_debug_outline"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun isDebugOutlineEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_DEBUG_OUTLINE, false)
        }

        fun setDebugOutlineEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DEBUG_OUTLINE, enabled)
                .apply()
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var speechManager: PrioritySpeechManager
    private val mainHandler = Handler(Looper.getMainLooper())

    // Window 1: Invisible touch anchor exactly over the target EditText
    private var touchAnchorView: View? = null
    private var touchAnchorParams: WindowManager.LayoutParams? = null

    // Window 2: Non-touchable waveform HUD shown ONLY while holding & recording
    private var waveformHudView: View? = null
    private var waveformHudParams: WindowManager.LayoutParams? = null
    private var waveformPanel: LinearLayout? = null
    private var waveformView: WaveformView? = null
    private var tvRecordingStatus: TextView? = null
    private var tvElapsedTimer: TextView? = null
    private var tvPartialTranscript: TextView? = null
    private var tvSwipeCancelHint: TextView? = null

    private var latestKeyboardVisible = false
    private var latestTargetRect: Rect? = null

    private var isHoldingForVoice = false
    private var isCancelZone = false
    private var downRawY = 0f
    private var recordingStartMs = 0L

    private val holdTriggerDelayMs = 95L
    private val cancelSwipeThresholdDp = 95f

    private var lastAnchorX = Int.MIN_VALUE
    private var lastAnchorY = Int.MIN_VALUE
    private var lastAnchorW = -1
    private var lastAnchorH = -1

    private val startHoldRunnable = Runnable {
        beginVoiceRecording()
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
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        speechManager = PrioritySpeechManager(this)
        speechManager.preWarm()

        startForegroundSafely()
        attachWindows()

        VoiceAccessibilityService.setStateListener { keyboardVisible, targetRect ->
            latestKeyboardVisible = keyboardVisible
            latestTargetRect = targetRect
            syncTouchAnchorWindow()
        }
        VoiceAccessibilityService.instance?.requestImmediateBoundsSync()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_DEBUG_OUTLINE -> {
                val enabled = intent.getBooleanExtra(EXTRA_DEBUG_OUTLINE, false)
                setDebugOutlineEnabled(this, enabled)
                applyTouchAnchorStyle()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        VoiceAccessibilityService.setStateListener(null)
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
                description = "입력창을 꾹 눌러 바로 음성 입력하는 기능을 유지합니다."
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
            .setContentTitle("원터치 음성바 활성화됨")
            .setContentText("채팅 입력창을 꾹 누르면 바로 파형과 함께 음성 입력됩니다.")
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
        // 1. Invisible touch anchor window
        val anchor = View(this)
        touchAnchorView = anchor
        applyTouchAnchorStyle()

        val anchorParams = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        touchAnchorParams = anchorParams
        anchor.visibility = View.GONE
        anchor.setOnTouchListener { _, event ->
            handleAnchorTouch(event)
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
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dpToPx(84)
            windowAnimations = 0
        }
        waveformHudParams = hudParams
        hud.visibility = View.GONE

        try {
            windowManager.addView(anchor, anchorParams)
            windowManager.addView(hud, hudParams)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay windows: ${e.message}")
            Toast.makeText(this, "오버레이 권한을 확인해 주세요.", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
    }

    private fun detachWindows() {
        touchAnchorView?.let {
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
        touchAnchorView = null
        touchAnchorParams = null
        waveformHudView = null
        waveformHudParams = null
    }

    private fun applyTouchAnchorStyle() {
        val anchor = touchAnchorView ?: return
        if (isDebugOutlineEnabled(this)) {
            anchor.setBackgroundResource(R.drawable.bg_touch_anchor_debug)
        } else {
            anchor.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun syncTouchAnchorWindow() {
        val anchor = touchAnchorView ?: return
        val params = touchAnchorParams ?: return

        // Never move or hide the anchor mid-recording so the touch stream is never broken
        if (isHoldingForVoice) return

        val rect = latestTargetRect
        if (latestKeyboardVisible || rect == null || rect.width() < 48 || rect.height() < 24) {
            if (anchor.visibility != View.GONE) {
                anchor.visibility = View.GONE
            }
            return
        }

        val wasGone = anchor.visibility != View.VISIBLE
        val boundsChanged = lastAnchorX != rect.left ||
            lastAnchorY != rect.top ||
            lastAnchorW != rect.width() ||
            lastAnchorH != rect.height()

        if (!wasGone && !boundsChanged) return

        params.x = rect.left
        params.y = rect.top
        params.width = rect.width()
        params.height = rect.height()
        lastAnchorX = rect.left
        lastAnchorY = rect.top
        lastAnchorW = rect.width()
        lastAnchorH = rect.height()

        if (wasGone) {
            anchor.visibility = View.VISIBLE
        }
        try {
            windowManager.updateViewLayout(anchor, params)
        } catch (_: Exception) {
        }
    }

    private fun handleAnchorTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawY = event.rawY
                isHoldingForVoice = false
                isCancelZone = false
                speechManager.preWarm()
                mainHandler.removeCallbacks(startHoldRunnable)
                mainHandler.postDelayed(startHoldRunnable, holdTriggerDelayMs)
            }

            MotionEvent.ACTION_MOVE -> {
                if (isHoldingForVoice) {
                    val dragUpPx = downRawY - event.rawY
                    val nowCancel = dragUpPx > dpToPx(cancelSwipeThresholdDp.toInt())
                    if (nowCancel != isCancelZone) {
                        isCancelZone = nowCancel
                        updateCancelVisuals(nowCancel)
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(startHoldRunnable)

                if (!isHoldingForVoice) {
                    // Quick tap (< 120ms): hide invisible anchor & open keyboard just like a normal tap
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        touchAnchorView?.visibility = View.GONE
                        val a11y = VoiceAccessibilityService.instance
                        if (a11y != null) {
                            a11y.focusEditableAndShowKeyboard()
                        } else {
                            Toast.makeText(this, "접근성 서비스를 켜 주세요.", Toast.LENGTH_SHORT).show()
                        }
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

    private fun beginVoiceRecording() {
        isHoldingForVoice = true
        isCancelZone = false
        vibrateShort(25L)

        // Position waveform HUD cleanly right below top search bars (e.g. Naver) or right above bottom chat bars
        val hud = waveformHudView
        val hudParams = waveformHudParams
        if (hud != null && hudParams != null) {
            val screenHeight = resources.displayMetrics.heightPixels
            val rect = latestTargetRect
            if (rect != null && rect.top < screenHeight / 3) {
                hudParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                hudParams.y = (rect.bottom + dpToPx(12)).coerceIn(dpToPx(64), screenHeight / 2)
            } else {
                hudParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                val bottomOffset = if (rect != null) {
                    (screenHeight - rect.top + dpToPx(12)).coerceIn(dpToPx(64), screenHeight / 2)
                } else {
                    dpToPx(84)
                }
                hudParams.y = bottomOffset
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
        tvRecordingStatus?.text = "[$engineTag] 듣고 있어요... 손을 떼면 입력 후 키보드가 열립니다"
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

        // Snapshot current EditText & cursor position for real-time live streaming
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
                    touchAnchorView?.visibility = View.GONE
                    val a11y = VoiceAccessibilityService.instance
                    if (a11y != null) {
                        val ok = a11y.insertTextAndShowKeyboard(text)
                        if (!ok) {
                            Toast.makeText(
                                this@VoiceOverlayService,
                                "입력창에 텍스트를 넣지 못했습니다.",
                                Toast.LENGTH_SHORT
                            ).show()
                            syncTouchAnchorWindow()
                        }
                    } else {
                        Toast.makeText(
                            this@VoiceOverlayService,
                            "접근성 서비스를 먼저 활성화해 주세요.",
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

    private fun updateCancelVisuals(cancel: Boolean) {
        vibrateShort(15L)
        waveformView?.setCancelMode(cancel)
        if (cancel) {
            waveformPanel?.setBackgroundResource(R.drawable.bg_voice_bar_cancel)
            tvRecordingStatus?.text = "손을 떼면 녹음이 취소됩니다"
            tvElapsedTimer?.setTextColor(Color.parseColor("#FCA5A5"))
            tvSwipeCancelHint?.text = "취소 영역"
        } else {
            waveformPanel?.setBackgroundResource(R.drawable.bg_voice_bar_active)
            tvRecordingStatus?.text = "듣고 있어요... 손을 떼면 입력 후 키보드가 열립니다"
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
        syncTouchAnchorWindow()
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
