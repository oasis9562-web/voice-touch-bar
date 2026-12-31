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

    // Currently anchored input box identity & cached node for <1ms refresh without full tree scan
    private var currentAnchorPackage: String? = null
    private var currentAnchorViewId: String? = null
    private var cachedAnchorNode: AccessibilityNodeInfo? = null
    private var activeScreenPackage: String? = null
    private var activeScreenClass: String? = null

    // Monotonic generation counter to cancel stale delayed paste/verification callbacks
    private var insertGeneration: Long = 0L
    @Volatile
    private var lastTextChangedTimeMs: Long = 0L

    // Live real-time dictation session state
    private var isLiveSessionActive: Boolean = false
    private var livePrefix: String = ""
    private var liveSuffix: String = ""
    private var liveOriginalText: String = ""
    private var liveOriginalCursorStart: Int = 0
    private var liveOriginalCursorEnd: Int = 0
    private var liveNeedsLeadingSpace: Boolean = false
    private var liveLastInserted: String = ""

    private var scheduledSyncAtMs: Long = Long.MAX_VALUE
    private val syncRunnable = Runnable {
        scheduledSyncAtMs = Long.MAX_VALUE
        syncTargetEditableBounds()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "VoiceAccessibilityService connected")
        updateKeyboardVisibility()
        scheduleBoundsSync(30L)
    }

    override fun onDestroy() {
        super.onDestroy()
        clearCachedAnchor()
        mainHandler.removeCallbacksAndMessages(null)
        if (instance === this) {
            instance = null
        }
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString()
                val cls = event.className?.toString()
                updateKeyboardVisibility()

                // Ignore our own overlay window events so we don't hide our own anchor
                if (pkg != null && pkg != packageName) {
                    val screenChanged = pkg != activeScreenPackage || (cls != null && cls != activeScreenClass)
                    activeScreenPackage = pkg
                    if (cls != null) activeScreenClass = cls

                    if (screenChanged && !isLiveSessionActive) {
                        // Immediately hide old anchor in 0ms on Back / screen / dialog change -> ZERO ghosting!
                        hideAnchorImmediately()
                        if (!isKeyboardVisible) {
                            syncTargetEditableBounds()
                            // One quick follow-up after activity transition animation settles
                            scheduleBoundsSync(130L)
                        }
                        return
                    }
                }
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    scheduleBoundsSync(20L)
                }
            }

            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                updateKeyboardVisibility()
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    if (!fastRefreshCachedAnchor()) {
                        hideAnchorImmediately()
                        scheduleBoundsSync(0L)
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    if (!fastRefreshCachedAnchor()) {
                        // Anchor scrolled off-screen or detached -> hide immediately in 0ms, then rescan
                        hideAnchorImmediately()
                        scheduleBoundsSync(35L)
                    }
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    if (cachedAnchorNode != null) {
                        if (!fastRefreshCachedAnchor()) {
                            hideAnchorImmediately()
                            scheduleBoundsSync(40L)
                        }
                    } else {
                        scheduleBoundsSync(50L)
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                if (!isLiveSessionActive) {
                    captureCursorFromEvent(event)
                }
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                lastTextChangedTimeMs = android.os.SystemClock.uptimeMillis()
                if (!isLiveSessionActive) {
                    captureCursorFromNode(event.source, event.packageName?.toString())
                    if (!isKeyboardVisible && !fastRefreshCachedAnchor()) {
                        scheduleBoundsSync(50L)
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (!isLiveSessionActive) {
                    captureCursorFromNode(event.source, event.packageName?.toString())
                    if (!isKeyboardVisible) {
                        scheduleBoundsSync(30L)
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
        val now = android.os.SystemClock.uptimeMillis()
        val targetTime = now + delayMs
        if (targetTime >= scheduledSyncAtMs) return
        mainHandler.removeCallbacks(syncRunnable)
        scheduledSyncAtMs = targetTime
        if (delayMs <= 0L) {
            mainHandler.post(syncRunnable)
        } else {
            mainHandler.postDelayed(syncRunnable, delayMs)
        }
    }

    private fun clearCachedAnchor() {
        cachedAnchorNode?.let {
            try {
                it.recycle()
            } catch (_: Exception) {
            }
        }
        cachedAnchorNode = null
    }

    private fun hideAnchorImmediately() {
        clearCachedAnchor()
        currentAnchorPackage = null
        currentAnchorViewId = null
        if (currentTargetBounds != null) {
            currentTargetBounds = null
            notifyState()
        }
    }

    /**
     * <1ms fast-path: refreshes the already-tracked AccessibilityNodeInfo directly without
     * traversing the whole view tree. Returns true if the anchor is still valid & visible on screen.
     */
    private fun fastRefreshCachedAnchor(): Boolean {
        val cached = cachedAnchorNode ?: return false
        return try {
            if (!cached.refresh() || !cached.isEditable || !cached.isVisibleToUser || !cached.isEnabled) {
                false
            } else {
                val visibleRect = computeVisibleEditableRect(cached) ?: return false
                if (visibleRect != currentTargetBounds) {
                    currentTargetBounds = visibleRect
                    notifyState()
                }
                true
            }
        } catch (_: Exception) {
            false
        }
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
                hideAnchorImmediately()
            } else {
                // Sync immediately and again after keyboard slide-down animation finishes
                syncTargetEditableBounds()
                mainHandler.postDelayed({ syncTargetEditableBounds() }, 180L)
                mainHandler.postDelayed({ syncTargetEditableBounds() }, 360L)
            }
        }
    }

    private fun syncTargetEditableBounds() {
        if (isKeyboardVisible) {
            hideAnchorImmediately()
            return
        }

        val target = findTargetEditableNode()
        val newBounds: Rect? = if (target != null) {
            val visibleRect = computeVisibleEditableRect(target)
            if (visibleRect != null) {
                clearCachedAnchor()
                cachedAnchorNode = target // retain ownership for <1ms fast-path refresh
                currentAnchorPackage = target.packageName?.toString()
                currentAnchorViewId = target.viewIdResourceName
                visibleRect
            } else {
                target.recycle()
                clearCachedAnchor()
                currentAnchorPackage = null
                currentAnchorViewId = null
                null
            }
        } else {
            clearCachedAnchor()
            currentAnchorPackage = null
            currentAnchorViewId = null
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
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stateListener?.invoke(kb, rectCopy)
        } else {
            mainHandler.post {
                stateListener?.invoke(kb, rectCopy)
            }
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

        val myGen = ++insertGeneration

        try {
            val targetPkg = target.packageName?.toString()
            val targetId = target.viewIdResourceName

            val (prefix, suffix, needsLeadingSpace, rawStart, rawEnd, originalText) = if (isLiveSessionActive) {
                Sextuple(
                    livePrefix,
                    liveSuffix,
                    liveNeedsLeadingSpace,
                    liveOriginalCursorStart,
                    liveOriginalCursorEnd,
                    liveOriginalText
                )
            } else {
                val currentText = extractNodeTextDeep(target)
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
                Sextuple(
                    currentText.substring(0, s),
                    currentText.substring(e),
                    s > 0 && !currentText[s - 1].isWhitespace(),
                    s,
                    e,
                    currentText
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
            val alreadyInOriginal = originalText.contains(textToInsert)

            val targetBounds = Rect()
            target.getBoundsInScreen(targetBounds)

            lastPackageName = targetPkg
            lastViewId = targetId
            savedCursorStart = newCursorPos
            savedCursorEnd = newCursorPos
            hasSavedCursor = true

            val actionStartMs = android.os.SystemClock.uptimeMillis()
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
            }
            val setResult = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)

            // Fast synchronous verification for native EditText (e.g. KakaoTalk)
            val verifiedSync = if (setResult) {
                target.refresh()
                val actualAfter = extractNodeTextDeep(target)
                actualAfter == newText || (!alreadyInOriginal && actualAfter.contains(textToInsert))
            } else {
                false
            }

            if (verifiedSync) {
                finishNativeInsert(target, newCursorPos)
                return true
            }

            if (setResult) {
                // WebView / React / Chromium often applies ACTION_SET_TEXT asynchronously across IPC.
                // Wait briefly and re-verify before falling back to ACTION_PASTE so we NEVER double-insert.
                val boundsCopy = Rect(targetBounds)
                mainHandler.postDelayed({
                    if (myGen != insertGeneration) return@postDelayed
                    val refreshed = findTargetEditableNode()
                    var verifiedAsync = lastTextChangedTimeMs >= actionStartMs
                    if (refreshed != null) {
                        try {
                            val actualAfter = extractNodeTextDeep(refreshed)
                            if (actualAfter == newText || (!alreadyInOriginal && actualAfter.contains(textToInsert))) {
                                verifiedAsync = true
                            }
                            if (verifiedAsync) {
                                finishNativeInsert(refreshed, newCursorPos)
                                return@postDelayed
                            }
                        } finally {
                            refreshed.recycle()
                        }
                    }
                    if (!verifiedAsync) {
                        triggerUniversalPasteFallback(
                            myGen,
                            boundsCopy,
                            finalInsertion,
                            rawStart,
                            rawEnd,
                            newCursorPos,
                            alreadyInOriginal
                        )
                    }
                }, 120L)
                return true
            }

            // ACTION_SET_TEXT returned false immediately -> use universal focus+paste fallback
            triggerUniversalPasteFallback(
                myGen,
                Rect(targetBounds),
                finalInsertion,
                rawStart,
                rawEnd,
                newCursorPos,
                alreadyInOriginal
            )
            return true
        } finally {
            target.recycle()
        }
    }

    private fun finishNativeInsert(target: AccessibilityNodeInfo, newCursorPos: Int) {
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
    }

    private fun triggerUniversalPasteFallback(
        gen: Long,
        targetBounds: Rect,
        textToPaste: String,
        selStart: Int,
        selEnd: Int,
        expectedCursorPos: Int,
        alreadyInOriginal: Boolean
    ) {
        if (gen != insertGeneration) return
        Log.i(TAG, "ACTION_SET_TEXT unverified/rejected; switching to universal focus+paste fallback")
        val target = findTargetEditableNode()
        if (target != null) {
            try {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } finally {
                target.recycle()
            }
        }
        if (targetBounds.width() > 0 && targetBounds.height() > 0) {
            dispatchTapGesture(targetBounds.centerX().toFloat(), targetBounds.centerY().toFloat())
        }
        activateAndPasteUniversal(gen, textToPaste, selStart, selEnd, expectedCursorPos, alreadyInOriginal)
    }

    private fun activateAndPasteUniversal(
        gen: Long,
        textToPaste: String,
        selStart: Int,
        selEnd: Int,
        expectedCursorPos: Int,
        alreadyInOriginal: Boolean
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

        val trimmedTarget = textToPaste.trim()

        fun attemptPaste(retryRemaining: Int) {
            if (gen != insertGeneration) {
                restoreClipboardDelayed(cm, prevClip, 300L)
                return
            }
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
                val beforeText = extractNodeTextDeep(focused)
                // Guard: if text was already inserted asynchronously, never paste a duplicate!
                if (!alreadyInOriginal && trimmedTarget.isNotEmpty() && beforeText.contains(trimmedTarget)) {
                    applySelection(focused, expectedCursorPos)
                    restoreClipboardDelayed(cm, prevClip, 500L)
                    return
                }

                focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

                if (selStart in 0..beforeText.length && selEnd in selStart..beforeText.length) {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, selStart)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, selEnd)
                    }
                    focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }

                val pasted = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                if (pasted) {
                    // CRITICAL: Once ACTION_PASTE is accepted by Android/WebView, NEVER call it again.
                    // WebView/React updates the A11y tree asynchronously, so retrying on stale refresh
                    // caused 2x-3x duplicate pastes.
                    mainHandler.postDelayed({
                        if (gen != insertGeneration) return@postDelayed
                        val afterNode = findTargetEditableNode()
                        if (afterNode != null) {
                            try {
                                applySelection(afterNode, expectedCursorPos)
                            } finally {
                                afterNode.recycle()
                            }
                        }
                    }, 180L)
                    restoreClipboardDelayed(cm, prevClip, 600L)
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

    private data class Sextuple<A, B, C, D, E, F>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E,
        val sixth: F
    )

    /**
     * Quick-tap passthrough: focuses & clicks (plus tap gesture for WebViews) so normal typing opens immediately.
     */
    fun focusEditableAndShowKeyboard(): Boolean {
        val target = findTargetEditableNode() ?: return false
        return try {
            val bounds = computeVisibleEditableRect(target) ?: Rect().also { target.getBoundsInScreen(it) }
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

    /**
     * Extracts text from native EditText or WebView/React contenteditable nodes
     * (where text may live in child span/text nodes instead of the root editable node).
     */
    private fun extractNodeTextDeep(node: AccessibilityNodeInfo): String {
        val direct = extractRealText(node)
        if (direct.isNotEmpty() || node.childCount == 0) return direct

        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 4 || sb.length > 2000) return
            val count = n.childCount
            for (i in 0 until count) {
                val child = n.getChild(i) ?: continue
                try {
                    val t = extractRealText(child)
                    if (t.isNotEmpty()) {
                        sb.append(t)
                    } else if (child.childCount > 0) {
                        walk(child, depth + 1)
                    }
                } finally {
                    child.recycle()
                }
            }
        }
        walk(node, 0)
        return sb.toString()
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

    /**
     * Returns the genuinely visible on-screen Rect of an editable node, or null if it is
     * off-screen, clipped out by a scrolled parent container, too small, or a full-screen container.
     */
    private fun computeVisibleEditableRect(node: AccessibilityNodeInfo): Rect? {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels
        val screenHeight = dm.heightPixels
        if (screenWidth <= 0 || screenHeight <= 0) return null

        val rawRect = Rect()
        node.getBoundsInScreen(rawRect)
        if (rawRect.width() < 48 || rawRect.height() < 24) return null
        if (rawRect.height() > (screenHeight * 0.65f).toInt()) return null

        val visible = Rect(rawRect)
        val screenRect = Rect(0, 0, screenWidth, screenHeight)
        if (!visible.intersect(screenRect)) return null

        // Intersect with owning window bounds
        try {
            val win = node.window
            if (win != null) {
                val winRect = Rect()
                win.getBoundsInScreen(winRect)
                if (winRect.width() > 0 && winRect.height() > 0) {
                    if (!visible.intersect(winRect)) return null
                }
            }
        } catch (_: Exception) {
        }

        // Intersect with scrollable ancestors so scrolled-off WebView/RecyclerView editables are rejected
        var parent: AccessibilityNodeInfo? = try {
            node.parent
        } catch (_: Exception) {
            null
        }
        var depth = 0
        while (parent != null && depth < 6) {
            val nextParent = try {
                parent.parent
            } catch (_: Exception) {
                null
            }
            try {
                if (parent.isScrollable) {
                    val parentRect = Rect()
                    parent.getBoundsInScreen(parentRect)
                    if (parentRect.width() > 0 && parentRect.height() > 0) {
                        if (!visible.intersect(parentRect)) {
                            nextParent?.recycle()
                            return null
                        }
                    }
                }
            } finally {
                parent.recycle()
            }
            parent = nextParent
            depth++
        }
        parent?.recycle()

        // Require at least 50% of the input height and minimum usable touch size to be visible on screen
        if (visible.width() < 48 || visible.height() < 24) return null
        if (visible.height() * 2 < rawRect.height()) return null
        return visible
    }

    private fun isTopBarPrimaryApp(pkg: String?): Boolean {
        if (pkg == null) return false
        return pkg == "com.nhn.android.search" ||
            pkg == "com.android.chrome" ||
            pkg == "com.sec.android.app.sbrowser" ||
            pkg == "com.naver.whale" ||
            pkg == "org.mozilla.firefox" ||
            pkg == "com.microsoft.emmx" ||
            pkg == "com.google.android.googlequicksearchbox"
    }

    private fun findTargetEditableNode(): AccessibilityNodeInfo? {
        val focused = try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Exception) {
            null
        }
        if (focused != null) {
            if (focused.isEditable && focused.isVisibleToUser && computeVisibleEditableRect(focused) != null) {
                return focused
            }
            focused.recycle()
        }

        val candidateRoots = mutableListOf<AccessibilityNodeInfo>()
        // Prioritize the foreground active application window first
        rootInActiveWindow?.let { candidateRoots.add(it) }
        if (candidateRoots.isEmpty()) {
            try {
                for (win in windows) {
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION && win.isActive) {
                        win.root?.let { candidateRoots.add(it) }
                    }
                }
                if (candidateRoots.isEmpty()) {
                    for (win in windows) {
                        if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                            win.root?.let { candidateRoots.add(it) }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        val rawEditables = mutableListOf<AccessibilityNodeInfo>()
        val budget = intArrayOf(260)
        for (root in candidateRoots) {
            collectEditables(root, rawEditables, depth = 0, budget = budget)
            if (budget[0] <= 0) break
        }

        val validEditables = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        for (node in rawEditables) {
            val visibleRect = computeVisibleEditableRect(node)
            if (visibleRect != null) {
                validEditables.add(node to visibleRect)
            } else {
                node.recycle()
            }
        }

        if (validEditables.isEmpty()) {
            candidateRoots.forEach { it.recycle() }
            return null
        }

        var chosen: AccessibilityNodeInfo? = null

        // 1. Prefer the field the user most recently typed in if still visible on screen
        if (lastPackageName != null && lastViewId != null) {
            chosen = validEditables.firstOrNull { (node, _) ->
                node.packageName?.toString() == lastPackageName &&
                    node.viewIdResourceName == lastViewId
            }?.first
        }

        // 2. Keep tracking the currently anchored field if it is still visible on screen
        //    (prevents jumping from Naver's sticky top search bar to a lower input while scrolling)
        if (chosen == null && currentAnchorPackage != null) {
            if (currentAnchorViewId != null) {
                chosen = validEditables.firstOrNull { (node, _) ->
                    node.packageName?.toString() == currentAnchorPackage &&
                        node.viewIdResourceName == currentAnchorViewId
                }?.first
            } else {
                val prevRect = currentTargetBounds
                if (prevRect != null) {
                    chosen = validEditables.firstOrNull { (node, rect) ->
                        node.packageName?.toString() == currentAnchorPackage &&
                            kotlin.math.abs(rect.top - prevRect.top) <= 140
                    }?.first
                }
            }
        }

        // 3. Initial selection: top-bar primary apps (Naver, browsers) prefer topmost visible input;
        //    chat/messaging apps prefer bottommost visible input.
        if (chosen == null) {
            val activePkg = validEditables.first().first.packageName?.toString()
            chosen = if (isTopBarPrimaryApp(activePkg)) {
                validEditables.minByOrNull { (_, rect) -> rect.top }?.first
            } else {
                validEditables.maxByOrNull { (_, rect) -> rect.bottom }?.first
            }
        }

        for ((node, _) in validEditables) {
            if (node !== chosen) node.recycle()
        }
        for (root in candidateRoots) {
            if (root !== chosen) root.recycle()
        }
        return chosen
    }

    private fun collectEditables(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
        budget: IntArray
    ) {
        if (depth > 22 || budget[0] <= 0) return
        budget[0]--
        if (!node.isVisibleToUser) return
        if (node.isEditable && node.isEnabled) {
            out.add(AccessibilityNodeInfo.obtain(node))
            // An editable leaf rarely wraps another editable; skip descending into its children
            return
        }
        val count = node.childCount
        for (i in 0 until count) {
            if (budget[0] <= 0) break
            val child = node.getChild(i) ?: continue
            collectEditables(child, out, depth + 1, budget)
            child.recycle()
        }
    }
}
