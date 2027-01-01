package com.voicetouch.bar

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Manages Android SpeechRecognizer with:
 * 1. Priority: Exported Samsung Voice Input -> Exported Google Speech -> System Default.
 * 2. Unlimited continuous hold-to-talk: while the user keeps holding the input box,
 *    segment completions (onResults) and silence pauses (NO_MATCH / SPEECH_TIMEOUT)
 *    accumulate text and seamlessly chain into the next listening cycle until release.
 * 3. Beep suppression on seamless continuation restarts via safe temporary stream mute
 *    (only muting streams that were not already muted, and always restoring).
 */
class PrioritySpeechManager(private val context: Context) {

    data class EngineInfo(
        val label: String,
        val isSamsung: Boolean,
        val isGoogle: Boolean,
        val component: ComponentName?
    )

    interface Listener {
        fun onReady()
        fun onRmsChanged(rmsdB: Float)
        fun onPartialText(text: String)
        fun onFinalText(text: String)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "PrioritySpeechManager"
        private const val STOP_TIMEOUT_WITH_TEXT_MS = 550L
        private const val STOP_TIMEOUT_EMPTY_MS = 1200L
        private const val CONTINUATION_DELAY_MS = 40L
        private const val RETRY_DELAY_MS = 200L
        private const val BEEP_MUTE_DURATION_MS = 380L
        private const val PREFS_NAME = "voicetouch_prefs"
        private const val KEY_ENGINE_MODE = "speech_engine_mode"

        const val ENGINE_MODE_AUTO = "auto"
        const val ENGINE_MODE_SAMSUNG = "samsung"
        const val ENGINE_MODE_GOOGLE = "google"

        fun getEngineMode(context: Context): String {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ENGINE_MODE, ENGINE_MODE_AUTO) ?: ENGINE_MODE_AUTO
        }

        fun setEngineMode(context: Context, mode: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENGINE_MODE, mode)
                .apply()
        }

        fun getEngineModeLabel(mode: String): String {
            return when (mode) {
                ENGINE_MODE_SAMSUNG -> "삼성 음성 입력 우선"
                ENGINE_MODE_GOOGLE -> "Google 음성 입력 우선"
                else -> "자동 (삼성 우선 → Google)"
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var speechRecognizer: SpeechRecognizer? = null
    private var boundEngineKey: String? = null
    private var listener: Listener? = null

    private var engines: List<EngineInfo> = emptyList()
    private val failedComponents = mutableSetOf<String>()
    private var currentEngineIndex = 0

    private var sessionId = 0L
    private var isHolding = false
    private var isFinishing = false
    private var resultDelivered = false
    private var consecutiveTransientErrors = 0

    private val accumulatedText = StringBuilder()
    private var currentSegmentPartial = ""

    // Track streams we temporarily muted for continuation beep suppression
    private val tempMutedStreams = mutableSetOf<Int>()

    private val unmuteRunnable = Runnable {
        restoreMutedStreams()
    }

    private val finishTimeoutRunnable = Runnable {
        if (!resultDelivered && isFinishing) {
            deliverFinalOrError()
        }
    }

    init {
        refreshEngines()
    }

    /**
     * Pre-creates and binds SpeechRecognizer on the main thread so the remote RecognitionService
     * IPC connection is already warm before the user finishes holding the floating mic button.
     */
    fun preWarm() {
        mainHandler.post {
            if (isHolding || isFinishing) return@post
            if (engines.isEmpty()) refreshEngines()
            val engine = engines.getOrNull(0)
            val key = engineKey(engine)
            if (speechRecognizer != null && boundEngineKey == key) return@post
            destroyRecognizer()
            createRecognizerForEngine(engine)
        }
    }

    fun reloadEnginePreference() {
        mainHandler.post {
            failedComponents.clear()
            refreshEngines()
            if (!isHolding && !isFinishing) {
                destroyRecognizer()
                preWarm()
            }
        }
    }

    private fun engineKey(engine: EngineInfo?): String {
        return engine?.component?.flattenToShortString() ?: "__default__"
    }

    private fun createRecognizerForEngine(engine: EngineInfo?): SpeechRecognizer? {
        return try {
            val r = if (engine?.component != null) {
                SpeechRecognizer.createSpeechRecognizer(context, engine.component)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
            speechRecognizer = r
            boundEngineKey = engineKey(engine)
            r
        } catch (e: Exception) {
            Log.w(TAG, "createSpeechRecognizer failed for ${engine?.component}: ${e.message}")
            null
        }
    }

    fun refreshEngines(): List<EngineInfo> {
        val pm = context.packageManager
        val intent = Intent(RecognitionService.SERVICE_INTERFACE)
        val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, 0)
        }

        val samsungServices = mutableListOf<EngineInfo>()
        val googleServices = mutableListOf<EngineInfo>()
        val otherServices = mutableListOf<EngineInfo>()

        for (ri in services) {
            val si = ri.serviceInfo ?: continue
            if (!si.exported) continue
            val pkg = si.packageName ?: continue
            val comp = ComponentName(pkg, si.name)
            val key = comp.flattenToShortString()
            if (failedComponents.contains(key)) continue

            val lower = pkg.lowercase()
            when {
                lower.contains("samsung") || lower.contains("sec.") || lower.contains("bixby") -> {
                    samsungServices.add(EngineInfo("삼성 음성 입력", isSamsung = true, isGoogle = false, component = comp))
                }
                lower.contains("google") -> {
                    googleServices.add(EngineInfo("Google 음성 입력", isSamsung = false, isGoogle = true, component = comp))
                }
                else -> {
                    otherServices.add(EngineInfo("기타 음성 입력", isSamsung = false, isGoogle = false, component = comp))
                }
            }
        }

        googleServices.sortBy { info ->
            val pkg = info.component?.packageName?.lowercase().orEmpty()
            when {
                pkg.contains("google.android.tts") -> 0
                pkg.contains("google.android.as") -> 1
                pkg.contains("googlequicksearchbox") -> 2
                else -> 3
            }
        }

        val mode = getEngineMode(context)
        val ordered = mutableListOf<EngineInfo>()
        when (mode) {
            ENGINE_MODE_GOOGLE -> {
                ordered.addAll(googleServices)
                ordered.addAll(samsungServices)
            }
            else -> {
                // AUTO or SAMSUNG: Samsung first, Google second
                ordered.addAll(samsungServices)
                ordered.addAll(googleServices)
            }
        }
        ordered.addAll(otherServices)
        ordered.add(EngineInfo("시스템 기본 음성", isSamsung = false, isGoogle = false, component = null))

        engines = ordered
        currentEngineIndex = 0
        return engines
    }

    fun getCurrentEngineLabel(): String {
        if (engines.isEmpty()) refreshEngines()
        return engines.getOrNull(currentEngineIndex)?.label ?: "시스템 기본 음성"
    }

    fun getDetectedSummary(): String {
        if (engines.isEmpty()) refreshEngines()
        val mode = getEngineMode(context)
        val hasSamsung = engines.any { it.isSamsung }
        val hasGoogle = engines.any { it.isGoogle }
        val activeLabel = engines.firstOrNull()?.label ?: "시스템 기본 음성"
        val modeTag = getEngineModeLabel(mode)
        return when {
            hasSamsung && hasGoogle -> "$activeLabel 사용 중 [$modeTag]"
            hasSamsung -> "삼성 음성 입력 사용 중 [$modeTag]"
            hasGoogle -> "Google 음성 입력 사용 중 (외부호출 삼성 엔진 없음)"
            else -> "시스템 기본 음성 인식"
        }
    }

    fun startListening(callback: Listener) {
        mainHandler.post {
            sessionId++
            val mySession = sessionId
            listener = callback
            accumulatedText.clear()
            currentSegmentPartial = ""
            resultDelivered = false
            isFinishing = false
            isHolding = true
            consecutiveTransientErrors = 0
            mainHandler.removeCallbacks(finishTimeoutRunnable)

            if (engines.isEmpty()) refreshEngines()
            currentEngineIndex = 0

            startCycle(mySession, isContinuation = false)
        }
    }

    private fun startCycle(mySession: Long, isContinuation: Boolean) {
        if (mySession != sessionId || resultDelivered || !isHolding) return

        val engine = engines.getOrNull(currentEngineIndex)
        val desiredKey = engineKey(engine)
        Log.d(TAG, "Starting cycle session=$mySession cont=$isContinuation engine=${engine?.label} warm=${speechRecognizer != null && boundEngineKey == desiredKey}")

        if (isContinuation) {
            suppressBeepBriefly()
        }

        val recognizer = if (speechRecognizer != null && boundEngineKey == desiredKey) {
            speechRecognizer!!
        } else {
            destroyRecognizer()
            createRecognizerForEngine(engine) ?: run {
                markEngineFailed(engine)
                if (advanceEngine()) {
                    startCycle(mySession, isContinuation)
                    return
                }
                val fallback = SpeechRecognizer.createSpeechRecognizer(context)
                speechRecognizer = fallback
                boundEngineKey = "__default__"
                fallback
            }
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (mySession != sessionId) return
                consecutiveTransientErrors = 0
                listener?.onReady()
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                if (mySession != sessionId || !isHolding) return
                listener?.onRmsChanged(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                if (mySession != sessionId) return
                Log.w(TAG, "onError=$error session=$mySession holding=$isHolding finishing=$isFinishing")
                mainHandler.removeCallbacks(finishTimeoutRunnable)
                destroyRecognizer()

                // User already released finger -> commit whatever was accumulated or partial!
                if (isFinishing) {
                    appendSegment(currentSegmentPartial)
                    currentSegmentPartial = ""
                    val total = accumulatedText.toString().trim()
                    if (total.isNotEmpty()) {
                        deliverText(mySession, total)
                    } else if (!resultDelivered) {
                        resultDelivered = true
                        isHolding = false
                        isFinishing = false
                        restoreMutedStreams()
                        listener?.onError(formatErrorMessage(error))
                    }
                    return
                }

                // User is STILL HOLDING: silence/no-match should NEVER cut off recording!
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    if (currentSegmentPartial.isNotBlank()) {
                        appendSegment(currentSegmentPartial)
                        currentSegmentPartial = ""
                        listener?.onPartialText(accumulatedText.toString())
                    }
                    scheduleNextContinuation(mySession, CONTINUATION_DELAY_MS)
                    return
                }

                // Blocked/unsupported engine -> mark failed and switch to fallback
                val isPermanentEngineError = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                if (isPermanentEngineError && engine?.component != null) {
                    markEngineFailed(engine)
                    if (advanceEngine()) {
                        scheduleNextContinuation(mySession, 120L)
                        return
                    }
                }

                // Transient error while holding -> retry cleanly up to 2 times
                val isTransientError = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                if (isTransientError && consecutiveTransientErrors < 2) {
                    consecutiveTransientErrors++
                    scheduleNextContinuation(mySession, RETRY_DELAY_MS)
                    return
                }
                if (isTransientError && advanceEngine()) {
                    consecutiveTransientErrors = 0
                    scheduleNextContinuation(mySession, 150L)
                    return
                }

                // Unrecoverable error: if we already have accumulated speech, deliver it instead of losing it
                val fallbackTotal = combinedTranscript()
                if (fallbackTotal.isNotBlank()) {
                    deliverText(mySession, fallbackTotal)
                    return
                }

                if (!resultDelivered) {
                    resultDelivered = true
                    isHolding = false
                    isFinishing = false
                    restoreMutedStreams()
                    listener?.onError(formatErrorMessage(error))
                }
            }

            override fun onResults(results: Bundle?) {
                if (mySession != sessionId) return
                mainHandler.removeCallbacks(finishTimeoutRunnable)

                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val segment = matches?.firstOrNull()?.trim().orEmpty().ifBlank { currentSegmentPartial }
                appendSegment(segment)
                currentSegmentPartial = ""

                val total = accumulatedText.toString().trim()

                if (isFinishing || !isHolding) {
                    // User released finger -> finalize all accumulated text!
                    if (total.isNotEmpty()) {
                        deliverText(mySession, total)
                    } else if (!resultDelivered) {
                        resultDelivered = true
                        isHolding = false
                        isFinishing = false
                        restoreMutedStreams()
                        listener?.onError("음성이 인식되지 않았습니다")
                    }
                } else {
                    // User is STILL HOLDING -> keep live preview updated and chain next cycle!
                    if (total.isNotEmpty()) {
                        listener?.onPartialText(total)
                    }
                    scheduleNextContinuation(mySession, CONTINUATION_DELAY_MS)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (mySession != sessionId) return
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val partial = matches?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotBlank()) {
                    currentSegmentPartial = partial
                    val combined = combinedTranscript()
                    if (combined.isNotBlank()) {
                        listener?.onPartialText(combined)
                    }
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 8000L)
        }

        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListening threw: ${e.message}")
            destroyRecognizer()
            markEngineFailed(engine)
            if (advanceEngine()) {
                scheduleNextContinuation(mySession, 120L)
            } else {
                val total = combinedTranscript()
                if (total.isNotBlank()) {
                    deliverText(mySession, total)
                } else {
                    resultDelivered = true
                    isHolding = false
                    restoreMutedStreams()
                    listener?.onError("음성 인식을 시작할 수 없습니다")
                }
            }
        }
    }

    private fun scheduleNextContinuation(mySession: Long, delayMs: Long) {
        mainHandler.postDelayed({
            if (mySession == sessionId && isHolding && !isFinishing && !resultDelivered) {
                startCycle(mySession, isContinuation = true)
            }
        }, delayMs)
    }

    /**
     * Called when the user lifts their finger. Stops the active cycle and commits all accumulated text.
     */
    fun stopAndCommit() {
        mainHandler.post {
            if (resultDelivered) return@post
            isHolding = false
            isFinishing = true

            val active = speechRecognizer
            if (active == null) {
                // Between continuation cycles -> commit accumulated text right away!
                deliverFinalOrError()
                return@post
            }

            try {
                active.stopListening()
            } catch (_: Exception) {
            }
            mainHandler.removeCallbacks(finishTimeoutRunnable)
            val timeoutMs = if (combinedTranscript().isNotBlank()) {
                STOP_TIMEOUT_WITH_TEXT_MS
            } else {
                STOP_TIMEOUT_EMPTY_MS
            }
            mainHandler.postDelayed(finishTimeoutRunnable, timeoutMs)
        }
    }

    fun cancel() {
        mainHandler.post {
            sessionId++
            isHolding = false
            isFinishing = false
            resultDelivered = true
            accumulatedText.clear()
            currentSegmentPartial = ""
            mainHandler.removeCallbacks(finishTimeoutRunnable)
            destroyRecognizer()
            restoreMutedStreams()
        }
    }

    fun release() {
        cancel()
        listener = null
    }

    private fun appendSegment(segment: String) {
        val clean = segment.trim()
        if (clean.isEmpty()) return
        if (accumulatedText.isNotEmpty() && !accumulatedText.last().isWhitespace()) {
            accumulatedText.append(' ')
        }
        accumulatedText.append(clean)
    }

    private fun combinedTranscript(): String {
        val base = accumulatedText.toString().trim()
        val partial = currentSegmentPartial.trim()
        return when {
            base.isEmpty() -> partial
            partial.isEmpty() -> base
            else -> "$base $partial"
        }
    }

    private fun deliverFinalOrError() {
        if (resultDelivered) return
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
        }
        val total = combinedTranscript()
        if (total.isNotBlank()) {
            deliverText(sessionId, total)
        } else {
            resultDelivered = true
            isHolding = false
            isFinishing = false
            restoreMutedStreams()
            listener?.onError("음성이 인식되지 않았습니다")
        }
    }

    private fun deliverText(mySession: Long, text: String) {
        if (mySession != sessionId || resultDelivered) return
        resultDelivered = true
        isHolding = false
        isFinishing = false
        mainHandler.removeCallbacks(finishTimeoutRunnable)
        restoreMutedStreams()
        listener?.onFinalText(text.trim())
    }

    private fun suppressBeepBriefly() {
        val streams = intArrayOf(
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM
        )
        for (stream in streams) {
            try {
                if (!audioManager.isStreamMute(stream)) {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                    tempMutedStreams.add(stream)
                }
            } catch (_: Exception) {
            }
        }
        mainHandler.removeCallbacks(unmuteRunnable)
        mainHandler.postDelayed(unmuteRunnable, BEEP_MUTE_DURATION_MS)
    }

    private fun restoreMutedStreams() {
        mainHandler.removeCallbacks(unmuteRunnable)
        if (tempMutedStreams.isEmpty()) return
        val toRestore = tempMutedStreams.toList()
        tempMutedStreams.clear()
        for (stream in toRestore) {
            try {
                audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            } catch (_: Exception) {
            }
        }
    }

    private fun markEngineFailed(engine: EngineInfo?) {
        val key = engine?.component?.flattenToShortString() ?: return
        failedComponents.add(key)
    }

    private fun advanceEngine(): Boolean {
        if (currentEngineIndex + 1 < engines.size) {
            currentEngineIndex++
            return true
        }
        return false
    }

    private fun destroyRecognizer() {
        val r = speechRecognizer ?: return
        speechRecognizer = null
        boundEngineKey = null
        try {
            r.cancel()
        } catch (_: Exception) {
        }
        try {
            r.destroy()
        } catch (_: Exception) {
        }
    }

    private fun formatErrorMessage(error: Int): String {
        return when (error) {
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "음성이 인식되지 않았습니다"
            SpeechRecognizer.ERROR_AUDIO -> "마이크 입력 오류 (다른 앱 사용 중일 수 있음)"
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 연결을 확인해 주세요"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "음성 엔진 준비 중 오류 (8) - 다시 눌러주세요"
            SpeechRecognizer.ERROR_CLIENT -> "음성 인식 클라이언트 오류 (5)"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한 오류 (9)"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "음성 서버 연결 끊김 (11)"
            else -> "음성 인식 오류 ($error)"
        }
    }
}
