package com.voicetouch.bar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * Foreground service that renders the persistent bottom hold-to-talk bar across all apps:
 * - Visible whenever the soft keyboard is closed.
 * - Press & hold (1 touch) -> immediately expands live waveform panel and starts recording.
 * - Release -> inserts recognized text at last cursor position and opens Samsung/Google keyboard.
 * - Automatically hides while the keyboard is open, and reappears when the keyboard is dismissed.
 */
class VoiceOverlayService : Service() {

    companion object {
        private const val TAG = "VoiceOverlayService"
        private const val CHANNEL_ID = "voicetouch_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "voicetouch_prefs"
        private const val KEY_BOTTOM_MARGIN_DP = "bottom_margin_dp"

        const val ACTION_START = "com.voicetouch.bar.ACTION_START"
        const val ACTION_STOP = "com.voicetouch.bar.ACTION_STOP"
        const val ACTION_UPDATE_MARGIN = "com.voicetouch.bar.ACTION_UPDATE_MARGIN"
        const val EXTRA_BOTTOM_MARGIN_DP = "extra_bottom_margin_dp"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun getSavedBottomMarginDp(context: Context): Int {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_BOTTOM_MARGIN_DP, 12)
        }

        fun saveBottomMarginDp(context: Context, dp: Int) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BOTTOM_MARGIN_DP, dp)
                .apply()
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var speechManager: PrioritySpeechManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var waveformPanel: LinearLayout? = null
    private var waveformView: WaveformView? = null
    private var holdBar: LinearLayout? = null
    private var tvRecordingStatus: TextView? = null
    private var tvPartialTranscript: TextView? = null
    private var tvSwipeCancelHint: TextView? = null
    private var tvBarPrompt: TextView? = null
    private var tvEngineBadge: TextView? = null

    private var isHoldingForVoice = false
    private var isCancelZone = false
    private var downRawY = 0f

    private val holdTriggerDelayMs = 110L
    private val cancelSwipeThresholdDp = 95f

    private val startHoldRunnable = Runnable {
        beginVoiceRecording()
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        speechManager = PrioritySpeechManager(this)

        startForegroundSafely()
        attachOverlayView()

        VoiceAccessibilityService.setKeyboardVisibilityListener { keyboardVisible ->
            updateBarVisibilityForKeyboard(keyboardVisible)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_MARGIN -> {
                val dp = intent.getIntExtra(EXTRA_BOTTOM_MARGIN_DP, getSavedBottomMarginDp(this))
                saveBottomMarginDp(this, dp)
                updateOverlayBottomMargin(dp)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        VoiceAccessibilityService.setKeyboardVisibilityListener(null)
        mainHandler.removeCallbacksAndMessages(null)
        speechManager.release()
        detachOverlayView()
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
                description = "화면 하단 원터치 음성 입력 바를 유지합니다."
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
            .setContentTitle("원터치 음성바 실행 중")
            .setContentText("하단 바를 꾹 누르면 즉시 음성 입력이 시작됩니다.")
            .setContentIntent(openPending)
            .addAction(0, "중지", stopPending)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachOverlayView() {
        if (overlayView != null) return

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_voice_bar, null)
        overlayView = view
        waveformPanel = view.findViewById(R.id.waveformPanel)
        waveformView = view.findViewById(R.id.waveformView)
        holdBar = view.findViewById(R.id.holdBar)
        tvRecordingStatus = view.findViewById(R.id.tvRecordingStatus)
        tvPartialTranscript = view.findViewById(R.id.tvPartialTranscript)
        tvSwipeCancelHint = view.findViewById(R.id.tvSwipeCancelHint)
        tvBarPrompt = view.findViewById(R.id.tvBarPrompt)
        tvEngineBadge = view.findViewById(R.id.tvEngineBadge)

        refreshEngineBadge()

        val marginPx = dpToPx(getSavedBottomMarginDp(this))
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = marginPx
        }
        layoutParams = params

        holdBar?.setOnTouchListener { _, event ->
            handleHoldBarTouch(event)
            true
        }

        try {
            windowManager.addView(view, params)
            updateBarVisibilityForKeyboard(VoiceAccessibilityService.isKeyboardVisible)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay view: ${e.message}")
            Toast.makeText(this, "오버레이 권한을 확인해 주세요.", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
    }

    private fun detachOverlayView() {
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        layoutParams = null
    }

    private fun updateOverlayBottomMargin(dp: Int) {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        params.y = dpToPx(dp)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun updateBarVisibilityForKeyboard(keyboardVisible: Boolean) {
        val view = overlayView ?: return
        if (isHoldingForVoice) {
            // Never hide mid-recording
            return
        }
        view.visibility = if (keyboardVisible) View.GONE else View.VISIBLE
    }

    private fun handleHoldBarTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawY = event.rawY
                isHoldingForVoice = false
                isCancelZone = false
                holdBar?.alpha = 0.88f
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
                holdBar?.alpha = 1.0f
                mainHandler.removeCallbacks(startHoldRunnable)

                if (!isHoldingForVoice) {
                    // Quick tap (< 110ms): open keyboard directly on the target input field
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        val a11y = VoiceAccessibilityService.instance
                        if (a11y != null) {
                            a11y.focusEditableAndShowKeyboard()
                        } else {
                            Toast.makeText(this, "접근성 서비스를 켜 주세요.", Toast.LENGTH_SHORT).show()
                        }
                    }
                    return
                }

                // Was actively recording while holding
                if (isCancelZone || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    speechManager.cancel()
                    collapseWaveformPanel()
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

        waveformPanel?.setBackgroundResource(R.drawable.bg_voice_bar_active)
        waveformPanel?.visibility = View.VISIBLE
        tvRecordingStatus?.text = "듣고 있어요... 손을 떼면 입력 후 키보드가 열립니다"
        tvPartialTranscript?.text = "말씀하세요..."
        tvSwipeCancelHint?.visibility = View.VISIBLE
        tvSwipeCancelHint?.text = "↑ 위로 밀면 취소"
        tvBarPrompt?.text = "누르고 있는 동안 녹음 중..."
        waveformView?.setCancelMode(false)
        waveformView?.startAnimation()

        speechManager.startListening(object : PrioritySpeechManager.Listener {
            override fun onReady() {
                mainHandler.post {
                    refreshEngineBadge()
                }
            }

            override fun onRmsChanged(rmsdB: Float) {
                mainHandler.post {
                    waveformView?.pushRmsDb(rmsdB)
                }
            }

            override fun onPartialText(text: String) {
                mainHandler.post {
                    tvPartialTranscript?.text = text
                }
            }

            override fun onFinalText(text: String) {
                mainHandler.post {
                    collapseWaveformPanel()
                    val a11y = VoiceAccessibilityService.instance
                    if (a11y != null) {
                        val ok = a11y.insertTextAndShowKeyboard(text)
                        if (!ok) {
                            Toast.makeText(
                                this@VoiceOverlayService,
                                "입력창을 찾지 못했습니다. 채팅 화면에서 사용해 주세요.",
                                Toast.LENGTH_SHORT
                            ).show()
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
                    collapseWaveformPanel()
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
            tvSwipeCancelHint?.text = "취소 영역"
        } else {
            waveformPanel?.setBackgroundResource(R.drawable.bg_voice_bar_active)
            tvRecordingStatus?.text = "듣고 있어요... 손을 떼면 입력 후 키보드가 열립니다"
            tvSwipeCancelHint?.text = "↑ 위로 밀면 취소"
        }
    }

    private fun collapseWaveformPanel() {
        isHoldingForVoice = false
        isCancelZone = false
        waveformView?.stopAnimation()
        waveformPanel?.visibility = View.GONE
        tvBarPrompt?.text = "꾹 눌러서 음성 입력"
        refreshEngineBadge()
        updateBarVisibilityForKeyboard(VoiceAccessibilityService.isKeyboardVisible)
    }

    private fun refreshEngineBadge() {
        val label = speechManager.getCurrentEngineLabel()
        val shortLabel = when {
            label.contains("삼성") -> "[삼성]"
            label.contains("Google") -> "[Google]"
            else -> ""
        }
        tvEngineBadge?.text = shortLabel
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
