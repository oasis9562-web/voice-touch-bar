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
 * 1. Samsung Voice Input (삼성 키보드/빅스비 음성 입력)
 * 2. Google Speech Recognition (Google 음성 입력)
 * 3. System default SpeechRecognizer
 *
 * Includes automatic fallback to Google if Samsung's RecognitionService fails to bind or errors out,
 * plus safe partial-result fallback when the user releases the hold bar.
 */
class PrioritySpeechManager(private val context: Context) {

    data class EngineInfo(
        val label: String,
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
        private const val STOP_TIMEOUT_MS = 1600L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var listener: Listener? = null

    private var engines: List<EngineInfo> = emptyList()
    private var activeEngineIndex = 0

    private var isListening = false
    private var isFinishing = false
    private var latestPartialText = ""
    private var resultDelivered = false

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
            val pkg = si.packageName ?: continue
            val comp = ComponentName(pkg, si.name)
            val lower = pkg.lowercase()
            when {
                lower.contains("samsung") || lower.contains("sec.") -> {
                    samsungServices.add(EngineInfo("삼성 음성 입력", comp))
                }
                lower.contains("google") -> {
                    googleServices.add(EngineInfo("Google 음성 입력", comp))
                }
                else -> {
                    otherServices.add(EngineInfo("기본 음성 입력", comp))
                }
            }
        }

        // Deduplicate & order: Samsung first, then Google, then others, then default null
        val ordered = mutableListOf<EngineInfo>()
        ordered.addAll(samsungServices)
        ordered.addAll(googleServices)
        ordered.addAll(otherServices)
        ordered.add(EngineInfo("시스템 기본 음성", null))

        engines = ordered
        if (activeEngineIndex >= engines.size) {
            activeEngineIndex = 0
        }
        return engines
    }

    fun getCurrentEngineLabel(): String {
        if (engines.isEmpty()) refreshEngines()
        return engines.getOrNull(activeEngineIndex)?.label ?: "시스템 기본 음성"
    }

    fun getDetectedSummary(): String {
        if (engines.isEmpty()) refreshEngines()
        val hasSamsung = engines.any { it.label.contains("삼성") }
        val hasGoogle = engines.any { it.label.contains("Google") }
        return when {
            hasSamsung && hasGoogle -> "삼성 음성 입력 (1순위) / Google 음성 입력 (대체)"
            hasSamsung -> "삼성 음성 입력 (1순위)"
            hasGoogle -> "Google 음성 입력 (기본)"
            else -> "시스템 기본 음성 인식"
        }
    }

    fun startListening(callback: Listener) {
        mainHandler.post {
            listener = callback
            latestPartialText = ""
            resultDelivered = false
            isFinishing = false
            isListening = true
            mainHandler.removeCallbacks(finishTimeoutRunnable)

            startWithCurrentEngine()
        }
    }

    private fun startWithCurrentEngine() {
        destroyRecognizer()
        if (engines.isEmpty()) refreshEngines()

        val engine = engines.getOrNull(activeEngineIndex)
        Log.d(TAG, "Starting SpeechRecognizer with engine: ${engine?.label} (${engine?.component})")

        val recognizer = try {
            if (engine?.component != null) {
                SpeechRecognizer.createSpeechRecognizer(context, engine.component)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed creating recognizer for ${engine?.component}: ${e.message}")
            if (tryFallbackEngine()) {
                startWithCurrentEngine()
                return
            }
            SpeechRecognizer.createSpeechRecognizer(context)
        }

        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                listener?.onReady()
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                if (isListening) {
                    listener?.onRmsChanged(rmsdB)
                }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                Log.w(TAG, "SpeechRecognizer error=$error, finishing=$isFinishing, partial='$latestPartialText'")
                mainHandler.removeCallbacks(finishTimeoutRunnable)

                // If user already released and we captured partial text, deliver it!
                if (isFinishing && latestPartialText.isNotBlank()) {
                    deliverText(latestPartialText)
                    return
                }

                // If Samsung engine failed to bind/init before speech, fallback to Google automatically
                val isEngineFailure = error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_SERVER
                if (isEngineFailure && !isFinishing && tryFallbackEngine()) {
                    Log.i(TAG, "Falling back to next speech engine: ${getCurrentEngineLabel()}")
                    startWithCurrentEngine()
                    return
                }

                if (!resultDelivered) {
                    resultDelivered = true
                    isListening = false
                    isFinishing = false
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "음성이 인식되지 않았습니다"
                        SpeechRecognizer.ERROR_AUDIO -> "마이크 입력 오류"
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 연결을 확인해 주세요"
                        else -> "음성 인식 오류 ($error)"
                    }
                    listener?.onError(msg)
                }
            }

            override fun onResults(results: Bundle?) {
                mainHandler.removeCallbacks(finishTimeoutRunnable)
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = matches?.firstOrNull()?.trim().orEmpty()
                val finalText = text.ifBlank { latestPartialText }
                if (finalText.isNotBlank()) {
                    deliverText(finalText)
                } else if (!resultDelivered) {
                    resultDelivered = true
                    isListening = false
                    isFinishing = false
                    listener?.onError("음성이 인식되지 않았습니다")
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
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
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
        }

        try {
            recognizer.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "startListening failed: ${e.message}")
            if (tryFallbackEngine()) {
                startWithCurrentEngine()
            } else {
                isListening = false
                listener?.onError("음성 인식을 시작할 수 없습니다")
            }
        }
    }

    /**
     * Called when the user releases the hold bar. Stops listening and waits briefly for final text.
     */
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

    /**
     * Called when the user swipes up to cancel recording.
     */
    fun cancel() {
        mainHandler.post {
            isListening = false
            isFinishing = false
            resultDelivered = true
            latestPartialText = ""
            mainHandler.removeCallbacks(finishTimeoutRunnable)
            try {
                speechRecognizer?.cancel()
            } catch (_: Exception) {
            }
            destroyRecognizer()
        }
    }

    fun release() {
        cancel()
        listener = null
    }

    private fun deliverFinalOrError() {
        if (resultDelivered) return
        if (latestPartialText.isNotBlank()) {
            deliverText(latestPartialText)
        } else {
            resultDelivered = true
            isFinishing = false
            isListening = false
            destroyRecognizer()
            listener?.onError("음성이 인식되지 않았습니다")
        }
    }

    private fun deliverText(text: String) {
        if (resultDelivered) return
        resultDelivered = true
        isListening = false
        isFinishing = false
        mainHandler.removeCallbacks(finishTimeoutRunnable)
        listener?.onFinalText(text)
    }

    private fun tryFallbackEngine(): Boolean {
        if (activeEngineIndex + 1 < engines.size) {
            activeEngineIndex++
            return true
        }
        return false
    }

    private fun destroyRecognizer() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }
}
