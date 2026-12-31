package com.voicetouch.bar

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * AccessibilityService responsible for:
 * 1. Detecting soft keyboard (Samsung / Google IME) show & hide events across all apps.
 * 2. Tracking the exact screen bounds (Rect) of the active/bottom editable input box
 *    so VoiceOverlayService can place an invisible touch anchor directly over it
 *    (e.g. KakaoTalk's "메시지 입력" box) with zero separate floating bar.
 * 3. Remembering the exact last cursor position when the user edits text and dismisses the keyboard.
 * 4. Inserting recognized speech at the remembered cursor position and immediately popping up
 *    Samsung/Google Keyboard for editing.
 */
class VoiceAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "VoiceA11yService"

        @Volatile
        var instance: VoiceAccessibilityService? = null
            private set

        @Volatile
        var isKeyboardVisible: Boolean = false
            private set

        @Volatile
        var currentTargetBounds: Rect? = null
            private set

        private var stateListener: ((keyboardVisible: Boolean, targetBounds: Rect?) -> Unit)? = null

        fun setStateListener(listener: ((keyboardVisible: Boolean, targetBounds: Rect?) -> Unit)?) {
            stateListener = listener
            listener?.invoke(isKeyboardVisible, currentTargetBounds?.let { Rect(it) })
        }

        fun isServiceRunning(): Boolean = instance != null
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // Saved cursor state across keyboard hide/show cycles
    private var lastPackageName: String? = null
    private var lastViewId: String? = null
    private var savedCursorStart: Int = -1
    private var savedCursorEnd: Int = -1
    private var hasSavedCursor: Boolean = false

    // Live real-time dictation session state
    private var isLiveSessionActive: Boolean = false
    private var livePrefix: String = ""
    private var liveSuffix: String = ""
    private var liveOriginalText: String = ""
    private var liveOriginalCursorStart: Int = 0
    private var liveOriginalCursorEnd: Int = 0
    private var liveNeedsLeadingSpace: Boolean = false
    private var liveLastInserted: String = ""

    private var syncScheduled = false
    private val syncRunnable = Runnable {
        syncScheduled = false
        syncTargetEditableBounds()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "VoiceAccessibilityService connected")
        updateKeyboardVisibility()
        scheduleBoundsSync(100L)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
        }
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                updateKeyboardVisibility()
                scheduleBoundsSync(100L)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    scheduleBoundsSync(140L)
                }
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                if (!isLiveSessionActive) {
                    captureCursorFromEvent(event)
                }
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (!isLiveSessionActive) {
                    captureCursorFromNode(event.source, event.packageName?.toString())
                    if (!isKeyboardVisible) {
                        scheduleBoundsSync(100L)
                    }
                }
            }
        }
    }

    fun requestImmediateBoundsSync() {
        mainHandler.post {
            updateKeyboardVisibility()
            syncTargetEditableBounds()
        }
    }

    private fun scheduleBoundsSync(delayMs: Long) {
        if (syncScheduled) return
        syncScheduled = true
        mainHandler.postDelayed(syncRunnable, delayMs)
    }

    private fun updateKeyboardVisibility() {
        val imeNowVisible = try {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (_: Exception) {
            false
        }

        if (imeNowVisible != isKeyboardVisible) {
            if (isKeyboardVisible && !imeNowVisible) {
                // Keyboard just dismissed: snapshot focused editable cursor before focus clears
                snapshotFocusedEditableCursor()
            }
            isKeyboardVisible = imeNowVisible
            Log.d(TAG, "Keyboard visibility -> $imeNowVisible (savedCursor=$savedCursorStart..$savedCursorEnd)")

            if (imeNowVisible) {
                currentTargetBounds = null
                notifyState()
            } else {
                // Sync immediately and again after keyboard slide-down animation finishes
                syncTargetEditableBounds()
                mainHandler.postDelayed({ syncTargetEditableBounds() }, 220L)
                mainHandler.postDelayed({ syncTargetEditableBounds() }, 450L)
            }
        }
    }

    private fun syncTargetEditableBounds() {
        if (isKeyboardVisible) {
            if (currentTargetBounds != null) {
                currentTargetBounds = null
                notifyState()
            }
            return
        }

        val target = findTargetEditableNode()
        val newBounds: Rect? = if (target != null) {
            try {
                val rect = Rect()
                target.getBoundsInScreen(rect)
                if (rect.width() >= 48 && rect.height() >= 24 && rect.top >= 0 && rect.left >= 0) {
                    rect
                } else {
                    null
                }
            } finally {
                target.recycle()
            }
        } else {
            null
        }

        if (newBounds != currentTargetBounds) {
            currentTargetBounds = newBounds
            notifyState()
        }
    }

    private fun notifyState() {
        val kb = isKeyboardVisible
        val rectCopy = currentTargetBounds?.let { Rect(it) }
        mainHandler.post {
            stateListener?.invoke(kb, rectCopy)
        }
    }

    private fun snapshotFocusedEditableCursor() {
        val focused = try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (focused.isEditable) {
                val start = focused.textSelectionStart
                val end = focused.textSelectionEnd
                if (start >= 0) {
                    lastPackageName = focused.packageName?.toString()
                    lastViewId = focused.viewIdResourceName
                    savedCursorStart = start
                    savedCursorEnd = if (end >= start) end else start
                    hasSavedCursor = true
                }
            }
        } finally {
            focused.recycle()
        }
    }

    private fun captureCursorFromEvent(event: AccessibilityEvent) {
        val source = event.source
        if (source != null) {
            try {
                if (source.isEditable) {
                    val start = if (source.textSelectionStart >= 0) source.textSelectionStart else event.fromIndex
                    val end = if (source.textSelectionEnd >= 0) source.textSelectionEnd else event.toIndex
                    if (start >= 0) {
                        lastPackageName = source.packageName?.toString() ?: event.packageName?.toString()
                        lastViewId = source.viewIdResourceName
                        savedCursorStart = start
                        savedCursorEnd = if (end >= start) end else start
                        hasSavedCursor = true
                    }
                }
            } finally {
                source.recycle()
            }
        } else if (event.fromIndex >= 0) {
            lastPackageName = event.packageName?.toString()
            savedCursorStart = event.fromIndex
            savedCursorEnd = if (event.toIndex >= event.fromIndex) event.toIndex else event.fromIndex
            hasSavedCursor = true
        }
    }

    private fun captureCursorFromNode(node: AccessibilityNodeInfo?, pkgFallback: String?) {
        if (node == null) return
        try {
            if (node.isEditable) {
                val start = node.textSelectionStart
                val end = node.textSelectionEnd
                lastPackageName = node.packageName?.toString() ?: pkgFallback
                lastViewId = node.viewIdResourceName
                if (start >= 0) {
                    savedCursorStart = start
                    savedCursorEnd = if (end >= start) end else start
                    hasSavedCursor = true
                }
            }
        } finally {
            node.recycle()
        }
    }

    /**
     * Snapshots the current EditText text and cursor position when the user begins holding
     * the input box so partial speech results can stream live into the chat box without duplication.
     */
    fun beginLiveDictation(): Boolean {
        val target = findTargetEditableNode() ?: return false
        return try {
            val currentText = extractRealText(target)
            val targetPkg = target.packageName?.toString()
            val targetId = target.viewIdResourceName

            val sameFieldAsSaved = hasSavedCursor &&
                targetPkg == lastPackageName &&
                (lastViewId == null || targetId == null || lastViewId == targetId)

            val (rawStart, rawEnd) = when {
                sameFieldAsSaved && savedCursorStart in 0..currentText.length -> {
                    savedCursorStart to savedCursorEnd.coerceIn(savedCursorStart, currentText.length)
                }
                target.textSelectionStart in 0..currentText.length -> {
                    val s = target.textSelectionStart
                    val e = target.textSelectionEnd.coerceIn(s, currentText.length)
                    s to e
                }
                else -> {
                    currentText.length to currentText.length
                }
            }

            lastPackageName = targetPkg
            lastViewId = targetId
            liveOriginalText = currentText
            liveOriginalCursorStart = rawStart
            liveOriginalCursorEnd = rawEnd
            livePrefix = currentText.substring(0, rawStart)
            liveSuffix = currentText.substring(rawEnd)
            liveNeedsLeadingSpace = rawStart > 0 && !currentText[rawStart - 1].isWhitespace()
            liveLastInserted = ""
            isLiveSessionActive = true
            true
        } finally {
            target.recycle()
        }
    }

    /**
     * Streams partial speech text directly into the chat input box in real time while holding,
     * keeping the keyboard closed until the user releases.
     */
    fun updateLiveDictation(partialText: String) {
        val trimmed = partialText.trim()
        if (trimmed.isEmpty() || trimmed == liveLastInserted) return
        if (!isLiveSessionActive) {
            if (!beginLiveDictation()) return
        }

        val target = findTargetEditableNode() ?: return
        try {
            val finalInsertion = if (liveNeedsLeadingSpace && !trimmed.first().isWhitespace()) {
                " $trimmed"
            } else {
                trimmed
            }
            val newText = livePrefix + finalInsertion + liveSuffix
            val newCursorPos = livePrefix.length + finalInsertion.length

            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
            }
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)) {
                liveLastInserted = trimmed
                applySelection(target, newCursorPos)
            }
        } finally {
            target.recycle()
        }
    }

    /**
     * Reverts any live-streamed partial text if the user swipes up to cancel or an error occurs.
     */
    fun cancelLiveDictation() {
        if (!isLiveSessionActive) return
        val hadInserted = liveLastInserted.isNotEmpty()
        val origText = liveOriginalText
        val origStart = liveOriginalCursorStart
        val origEnd = liveOriginalCursorEnd
        isLiveSessionActive = false
        liveLastInserted = ""

        if (!hadInserted) return
        val target = findTargetEditableNode() ?: return
        try {
            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, origText)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, origStart)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, origEnd)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        } finally {
            target.recycle()
        }
    }

    /**
     * Finalizes [spokenText] at the snapshotted cursor position (cleanly replacing any live partial text),
     * then immediately focuses & clicks the input box so Samsung/Google Keyboard opens for editing.
     */
    fun insertTextAndShowKeyboard(spokenText: String): Boolean {
        val textToInsert = spokenText.trim()
        if (textToInsert.isEmpty()) {
            cancelLiveDictation()
            return false
        }

        val target = findTargetEditableNode()
        if (target == null) {
            isLiveSessionActive = false
            Log.w(TAG, "No editable input node found on screen")
            return false
        }

        try {
            val targetPkg = target.packageName?.toString()
            val targetId = target.viewIdResourceName

            val (prefix, suffix, needsLeadingSpace, rawStart, rawEnd) = if (isLiveSessionActive) {
                Quintuple(livePrefix, liveSuffix, liveNeedsLeadingSpace, liveOriginalCursorStart, liveOriginalCursorEnd)
            } else {
                val currentText = extractRealText(target)
                val sameFieldAsSaved = hasSavedCursor &&
                    targetPkg == lastPackageName &&
                    (lastViewId == null || targetId == null || lastViewId == targetId)

                val (s, e) = when {
                    sameFieldAsSaved && savedCursorStart in 0..currentText.length -> {
                        savedCursorStart to savedCursorEnd.coerceIn(savedCursorStart, currentText.length)
                    }
                    target.textSelectionStart in 0..currentText.length -> {
                        val st = target.textSelectionStart
                        val en = target.textSelectionEnd.coerceIn(st, currentText.length)
                        st to en
                    }
                    else -> currentText.length to currentText.length
                }
                Quintuple(
                    currentText.substring(0, s),
                    currentText.substring(e),
                    s > 0 && !currentText[s - 1].isWhitespace(),
                    s,
                    e
                )
            }

            isLiveSessionActive = false
            liveLastInserted = ""

            val finalInsertion = if (needsLeadingSpace && !textToInsert.first().isWhitespace()) {
                " $textToInsert"
            } else {
                textToInsert
            }

            val newText = prefix + finalInsertion + suffix
            val newCursorPos = prefix.length + finalInsertion.length

            val targetBounds = Rect()
            target.getBoundsInScreen(targetBounds)

            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
            }
            val setResult = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)

            // Verify whether ACTION_SET_TEXT actually modified the field (WebView/React/Antigravity
            // often return true while silently ignoring ACTION_SET_TEXT before focus/click).
            val verifiedNativeInsert = if (setResult) {
                target.refresh()
                val actualAfter = extractRealText(target)
                actualAfter == newText || actualAfter.contains(textToInsert)
            } else {
                false
            }

            lastPackageName = targetPkg
            lastViewId = targetId
            savedCursorStart = newCursorPos
            savedCursorEnd = newCursorPos
            hasSavedCursor = true

            if (verifiedNativeInsert) {
                // Native EditText (e.g. KakaoTalk): open Samsung/Google keyboard immediately
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                applySelection(target, newCursorPos)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        softKeyboardController.showMode = SHOW_MODE_AUTO
                    } catch (_: Exception) {
                    }
                }

                mainHandler.postDelayed({
                    val refreshed = findTargetEditableNode()
                    if (refreshed != null) {
                        try {
                            applySelection(refreshed, newCursorPos)
                        } finally {
                            refreshed.recycle()
                        }
                    }
                }, 160L)
                return true
            }

            // Universal fallback for WebView / React / PWA / Antigravity / Chrome / custom editors:
            // 1. Activate & focus the input box via click + real tap gesture (opens keyboard & editor)
            // 2. Paste via clipboard ACTION_PASTE once focused (triggers standard onPaste/onChange)
            Log.i(TAG, "ACTION_SET_TEXT unverified/rejected; switching to universal focus+paste fallback")
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (targetBounds.width() > 0 && targetBounds.height() > 0) {
                dispatchTapGesture(targetBounds.centerX().toFloat(), targetBounds.centerY().toFloat())
            }
            activateAndPasteUniversal(finalInsertion, rawStart, rawEnd, newCursorPos)
            return true
        } finally {
            target.recycle()
        }
    }

    private fun activateAndPasteUniversal(
        textToPaste: String,
        selStart: Int,
        selEnd: Int,
        expectedCursorPos: Int
    ) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val prevClip = try {
            cm.primaryClip
        } catch (_: Exception) {
            null
        }
        try {
            cm.setPrimaryClip(ClipData.newPlainText("voicetouch", textToPaste))
        } catch (e: Exception) {
            Log.w(TAG, "Failed setting clipboard for universal paste: ${e.message}")
            return
        }

        fun attemptPaste(retryRemaining: Int) {
            val focused = findTargetEditableNode()
            if (focused == null) {
                if (retryRemaining > 0) {
                    mainHandler.postDelayed({ attemptPaste(retryRemaining - 1) }, 220L)
                } else {
                    restoreClipboardDelayed(cm, prevClip, 500L)
                }
                return
            }

            try {
                val beforeText = extractRealText(focused)
                focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

                if (selStart in 0..beforeText.length && selEnd in selStart..beforeText.length) {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, selStart)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, selEnd)
                    }
                    focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }

                val pasted = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                focused.refresh()
                val afterText = extractRealText(focused)
                val verified = pasted && (afterText != beforeText || afterText.contains(textToPaste.trim()))

                if (verified) {
                    applySelection(focused, expectedCursorPos)
                    restoreClipboardDelayed(cm, prevClip, 500L)
                } else if (retryRemaining > 0) {
                    mainHandler.postDelayed({ attemptPaste(retryRemaining - 1) }, 220L)
                } else {
                    restoreClipboardDelayed(cm, prevClip, 500L)
                }
            } finally {
                focused.recycle()
            }
        }

        // Wait briefly for WebView/React editor to gain focus after tap gesture
        mainHandler.postDelayed({ attemptPaste(retryRemaining = 2) }, 240L)
    }

    private fun restoreClipboardDelayed(
        cm: ClipboardManager,
        prevClip: ClipData?,
        delayMs: Long
    ) {
        if (prevClip == null) return
        mainHandler.postDelayed({
            try {
                cm.setPrimaryClip(prevClip)
            } catch (_: Exception) {
            }
        }, delayMs)
    }

    private fun dispatchTapGesture(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 40L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "dispatchTapGesture failed: ${e.message}")
        }
    }

    private data class Quintuple<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E
    )

    /**
     * Quick-tap passthrough: focuses & clicks (plus tap gesture for WebViews) so normal typing opens immediately.
     */
    fun focusEditableAndShowKeyboard(): Boolean {
        val target = findTargetEditableNode() ?: return false
        return try {
            val bounds = Rect()
            target.getBoundsInScreen(bounds)
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (bounds.width() > 0 && bounds.height() > 0) {
                dispatchTapGesture(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            }
            if (hasSavedCursor && savedCursorStart >= 0) {
                val pos = savedCursorStart
                mainHandler.postDelayed({
                    val refreshed = findTargetEditableNode()
                    if (refreshed != null) {
                        try {
                            applySelection(refreshed, pos)
                        } finally {
                            refreshed.recycle()
                        }
                    }
                }, 180L)
            }
            true
        } finally {
            target.recycle()
        }
    }

    private fun extractRealText(node: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) {
            return ""
        }
        val text = node.text?.toString() ?: return ""
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString() else null
        if (hint != null && text == hint) {
            return ""
        }
        return text
    }

    private fun applySelection(node: AccessibilityNodeInfo, pos: Int) {
        val textLen = extractRealText(node).length
        val safePos = pos.coerceIn(0, textLen)
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, safePos)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, safePos)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
    }

    private fun pasteFallback(
        target: AccessibilityNodeInfo,
        text: String,
        selStart: Int,
        selEnd: Int
    ): Boolean {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val prevClip = cm.primaryClip
            cm.setPrimaryClip(ClipData.newPlainText("voicetouch", text))
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, selStart)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, selEnd)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            val pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (prevClip != null) {
                mainHandler.postDelayed({
                    try {
                        cm.setPrimaryClip(prevClip)
                    } catch (_: Exception) {
                    }
                }, 400L)
            }
            pasted
        } catch (e: Exception) {
            Log.w(TAG, "Paste fallback failed: ${e.message}")
            false
        }
    }

    private fun findTargetEditableNode(): AccessibilityNodeInfo? {
        val focused = try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Exception) {
            null
        }
        if (focused != null) {
            if (focused.isEditable && focused.isVisibleToUser) {
                return focused
            }
            focused.recycle()
        }

        val candidateRoots = mutableListOf<AccessibilityNodeInfo>()
        try {
            for (win in windows) {
                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    win.root?.let { candidateRoots.add(it) }
                }
            }
        } catch (_: Exception) {
        }
        if (candidateRoots.isEmpty()) {
            rootInActiveWindow?.let { candidateRoots.add(it) }
        }

        val editables = mutableListOf<AccessibilityNodeInfo>()
        for (root in candidateRoots) {
            collectEditables(root, editables)
        }

        if (editables.isEmpty()) {
            candidateRoots.forEach { it.recycle() }
            return null
        }

        var chosen: AccessibilityNodeInfo? = null
        if (lastPackageName != null && lastViewId != null) {
            chosen = editables.firstOrNull {
                it.packageName?.toString() == lastPackageName &&
                    it.viewIdResourceName == lastViewId
            }
        }

        if (chosen == null) {
            chosen = editables.maxByOrNull { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                rect.bottom
            }
        }

        for (node in editables) {
            if (node !== chosen) node.recycle()
        }
        for (root in candidateRoots) {
            if (root !== chosen) root.recycle()
        }
        return chosen
    }

    private fun collectEditables(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (node.isEditable && node.isVisibleToUser && node.isEnabled) {
            out.add(AccessibilityNodeInfo.obtain(node))
        }
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            collectEditables(child, out)
            child.recycle()
        }
    }
}
