package com.voicetouch.bar

import android.content.Context
import android.provider.Settings
import android.view.inputmethod.InputMethodManager

/**
 * Checks installed and active system keyboards with Samsung Keyboard as priority #1
 * and Google Keyboard (Gboard) as priority #2.
 */
object KeyboardHelper {

    private val samsungPackages = listOf(
        "com.samsung.android.honeyboard",
        "com.sec.android.inputmethod"
    )

    private val googlePackages = listOf(
        "com.google.android.inputmethod.latin"
    )

    data class KeyboardStatus(
        val activeImeId: String,
        val activeLabel: String,
        val hasSamsung: Boolean,
        val hasGoogle: Boolean,
        val recommendedLabel: String,
        val isRecommendedActive: Boolean
    )

    fun inspectKeyboards(context: Context): KeyboardStatus {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val enabledList = imm.enabledInputMethodList
        val activeId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD
        ) ?: ""

        val samsungIme = enabledList.firstOrNull { ime ->
            samsungPackages.any { ime.packageName.contains(it, ignoreCase = true) } ||
                ime.packageName.contains("samsung", ignoreCase = true)
        }
        val googleIme = enabledList.firstOrNull { ime ->
            googlePackages.any { ime.packageName.contains(it, ignoreCase = true) }
        }

        val activeIme = enabledList.firstOrNull { it.id == activeId }
        val activeLabel = activeIme?.loadLabel(context.packageManager)?.toString()
            ?: activeId.substringBefore("/").ifBlank { "알 수 없음" }

        val recommendedLabel = when {
            samsungIme != null && googleIme != null -> "삼성 키보드 / Google 키보드"
            samsungIme != null -> "삼성 키보드"
            googleIme != null -> "Google 키보드 (Gboard)"
            else -> "시스템 기본 키보드"
        }

        val isSamsungActive = samsungIme != null && activeId == samsungIme.id
        val isGoogleActive = googleIme != null && activeId == googleIme.id
        val isRecommendedActive = isSamsungActive || isGoogleActive

        return KeyboardStatus(
            activeImeId = activeId,
            activeLabel = activeLabel,
            hasSamsung = samsungIme != null,
            hasGoogle = googleIme != null,
            recommendedLabel = recommendedLabel,
            isRecommendedActive = isRecommendedActive
        )
    }

    fun showKeyboardPicker(context: Context) {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showInputMethodPicker()
    }
}
