package com.voicetouch.bar

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
 * Manages Android SpeechRecognizer with priority:
 * 1. Exported Samsung Voice Input RecognitionService (삼성 음성 입력)
 * 2. Exported Google Speech RecognitionService (Google 음성 입력)
 * 3. System default SpeechRecognizer
 *
 * Key reliability fixes (v1.2.0):
 * - Always cancels & destroys SpeechRecognizer immediately after results/error so the microphone
 *   and binder are 100% released before Samsung/Google Keyboard opens.
 * - Uses monotonic sessionId so stale callbacks from previous sessions never corrupt a new hold.
 * - Automatically retries once (after 220ms cleanup delay) on transient BUSY/CLIENT/AUDIO/DISCONNECTED errors.
 * - Skips non-exported RecognitionServices and gracefully falls back from blocked Samsung services to Google.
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
        private const val STOP_TIMEOUT_MS = 1800L
        private const val RETRY_DELAY_MS = 220L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var listener: Listener? = null

    private var engines: List<EngineInfo> = emptyList()
    private val failedComponents = mutableSetOf<String>()
    private var currentEngineIndex = 0

    private var sessionId = 0L
    private var isListening = false
    private var isFinishing = false
    private var latestPartialText = ""
    private var resultDelivered = false
    private var retriedCurrentSession = false

    private val finishTimeoutRunnable = Runnable {
        if (!resultDelivered && isFinishing) {
            deliverFinalOrError()
        }
    }

    init {
        refreshEngines()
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
                    // Prefer com.google.android.tts / com.google.android.as over legacy quicksearchbox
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

        val ordered = mutableListOf<EngineInfo>()
        ordered.addAll(samsungServices)
        ordered.addAll(googleServices)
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
        val hasSamsung = engines.any { it.isSamsung }
        val hasGoogle = engines.any { it.isGoogle }
        return when {
            hasSamsung && hasGoogle -> "삼성 음성 입력 (1순위) / Google 음성 입력 (대체)"
            hasSamsung -> "삼성 음성 입력 (1순위)"
            hasGoogle -> "Google 음성 입력 (기기에 외부호출 가능한 삼성 엔진 없음)"
            else -> "시스템 기본 음성 인식"
        }
    }

    fun startListening(callback: Listener) {
        mainHandler.post {
            sessionId++
            val mySession = sessionId
            listener = callback
            latestPartialText = ""
            resultDelivered = false
            isFinishing = false
            isListening = true
            retriedCurrentSession = false
            mainHandler.removeCallbacks(finishTimeoutRunnable)

            // Ensure any previous recognizer is completely torn down first
            destroyRecognizer()
            if (engines.isEmpty()) refreshEngines()
            currentEngineIndex = 0

            startWithCurrentEngine(mySession)
        }
    }

    private fun startWithCurrentEngine(mySession: Long) {
        if (mySession != sessionId || resultDelivered) return

        destroyRecognizer()
        val engine = engines.getOrNull(currentEngineIndex)
        Log.d(TAG, "Starting session=$mySession engine=${engine?.label} (${engine?.component})")

        val recognizer = try {
            if (engine?.component != null) {
                SpeechRecognizer.createSpeechRecognizer(context, engine.component)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        } catch (e: Exception) {
            Log.w(TAG, "createSpeechRecognizer failed for ${engine?.component}: ${e.message}")
            markEngineFailed(engine)
            if (advanceEngine()) {
                startWithCurrentEngine(mySession)
                return
            }
            SpeechRecognizer.createSpeechRecognizer(context)
        }

        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (mySession != sessionId) return
                listener?.onReady()
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                if (mySession != sessionId || !isListening) return
                listener?.onRmsChanged(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                if (mySession != sessionId) return
                Log.w(TAG, "onError=$error session=$mySession engine=${engine?.label} finishing=$isFinishing partial='$latestPartialText'")
                mainHandler.removeCallbacks(finishTimeoutRunnable)

                // Always tear down recognizer immediately on error to release mic/binder
                destroyRecognizer()

                // If user already released and we have partial text, commit it instead of showing an error!
                if (isFinishing && latestPartialText.isNotBlank()) {
                    deliverText(mySession, latestPartialText)
                    return
                }

                // If Samsung (or non-default) engine is blocked by permission/unavailable, mark failed & fallback
                val isPermanentEngineError = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                if (isPermanentEngineError && engine?.component != null) {
                    markEngineFailed(engine)
                    if (!isFinishing && advanceEngine()) {
                        mainHandler.postDelayed({ startWithCurrentEngine(mySession) }, 120L)
                        return
                    }
                }

                // Transient busy/client/audio/disconnected errors (common right after keyboard dismiss):
                // Retry ONCE after a short cleanup delay before failing!
                val isTransientError = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                if (isTransientError && !isFinishing && !retriedCurrentSession) {
                    retriedCurrentSession = true
                    Log.i(TAG, "Transient error=$error; retrying session=$mySession in ${RETRY_DELAY_MS}ms")
                    mainHandler.postDelayed({
                        if (mySession == sessionId && isListening && !resultDelivered) {
                            startWithCurrentEngine(mySession)
                        }
                    }, RETRY_DELAY_MS)
                    return
                }

                // If retry still failed on a specific engine, try next engine in priority list
                if (isTransientError && !isFinishing && advanceEngine()) {
                    retriedCurrentSession = false
                    mainHandler.postDelayed({
                        if (mySession == sessionId && isListening && !resultDelivered) {
                            startWithCurrentEngine(mySession)
                        }
                    }, 150L)
                    return
                }

                if (!resultDelivered) {
                    resultDelivered = true
                    isListening = false
                    isFinishing = false
                    listener?.onError(formatErrorMessage(error))
                }
            }

            override fun onResults(results: Bundle?) {
                if (mySession != sessionId) return
                mainHandler.removeCallbacks(finishTimeoutRunnable)
                destroyRecognizer()

                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull()?.trim().orEmpty()
                val finalText = text.ifBlank { latestPartialText }
                if (finalText.isNotBlank()) {
                    deliverText(mySession, finalText)
                } else if (!resultDelivered) {
                    resultDelivered = true
                    isListening = false
                    isFinishing = false
                    listener?.onError("음성이 인식되지 않았습니다")
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (mySession != sessionId) return
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val partial = matches?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotBlank()) {
                    latestPartialText = partial
                    listener?.onPartialText(partial)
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
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
        }

        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListening threw: ${e.message}")
            destroyRecognizer()
            markEngineFailed(engine)
            if (advanceEngine()) {
                mainHandler.postDelayed({ startWithCurrentEngine(mySession) }, 120L)
            } else {
                resultDelivered = true
                isListening = false
                listener?.onError("음성 인식을 시작할 수 없습니다")
            }
        }
    }

    fun stopAndCommit() {
        mainHandler.post {
            if (!isListening || resultDelivered) return@post
            isFinishing = true
            isListening = false
            try {
                speechRecognizer?.stopListening()
            } catch (_: Exception) {
            }
            mainHandler.removeCallbacks(finishTimeoutRunnable)
            mainHandler.postDelayed(finishTimeoutRunnable, STOP_TIMEOUT_MS)
        }
    }

    fun cancel() {
        mainHandler.post {
            sessionId++
            isListening = false
            isFinishing = false
            resultDelivered = true
            latestPartialText = ""
            mainHandler.removeCallbacks(finishTimeoutRunnable)
            destroyRecognizer()
        }
    }

    fun release() {
        cancel()
        listener = null
    }

    private fun deliverFinalOrError() {
        if (resultDelivered) return
        destroyRecognizer()
        if (latestPartialText.isNotBlank()) {
            deliverText(sessionId, latestPartialText)
        } else {
            resultDelivered = true
            isFinishing = false
            isListening = false
            listener?.onError("음성이 인식되지 않았습니다")
        }
    }

    private fun deliverText(mySession: Long, text: String) {
        if (mySession != sessionId || resultDelivered) return
        resultDelivered = true
        isListening = false
        isFinishing = false
        mainHandler.removeCallbacks(finishTimeoutRunnable)
        // Always release recognizer immediately so microphone is free before keyboard opens
        destroyRecognizer()
        listener?.onFinalText(text)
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
