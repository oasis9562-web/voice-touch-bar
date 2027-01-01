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
        var autoScanEnabled: Boolean = false

        @Volatile
        var isKeyboardVisible: Boolean = false
            private set

        @Volatile
        var currentTargetBounds: Rect? = null
            private set

        private var stateListener: ((keyboardVisible: Boolean, targetBounds: Rect?) -> Unit)? = null

        fun setStateListener(listener: ((keyboardVisible: Boolean, targetBounds: Rect?) -> Unit)?) {
            stateListener = listener
            if (autoScanEnabled) {
                listener?.invoke(isKeyboardVisible, currentTargetBounds?.let { Rect(it) })
            }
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
    private var isCurrentAnchorPlaceholder: Boolean = false
    private var activeScreenPackage: String? = null
    private var activeScreenClass: String? = null

    private val rectCachePrefs by lazy {
        getSharedPreferences("voicetouch_screen_rect_cache", Context.MODE_PRIVATE)
    }
    private val rectMemoryCache = HashMap<String, String>()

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
    private var lastLiveUpdateMs: Long = 0L

    private var scheduledSyncAtMs: Long = Long.MAX_VALUE
    private val syncRunnable = Runnable {
        scheduledSyncAtMs = Long.MAX_VALUE
        syncTargetEditableBounds()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "VoiceAccessibilityService connected (autoScan=$autoScanEnabled)")
        if (autoScanEnabled) {
            updateKeyboardVisibility()
            scheduleBoundsSync(30L)
        }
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

        // Ultra-lightweight floating-button mode: zero background tree scanning!
        if (!autoScanEnabled) {
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                    if (!isLiveSessionActive) {
                        captureCursorFromEvent(event)
                    }
                }
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    lastTextChangedTimeMs = android.os.SystemClock.uptimeMillis()
                    if (!isLiveSessionActive) {
                        captureCursorFromNode(event.source, event.packageName?.toString())
                    }
                }
                AccessibilityEvent.TYPE_VIEW_FOCUSED,
                AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                    if (!isLiveSessionActive) {
                        captureCursorFromNode(event.source, event.packageName?.toString())
                    }
                }
            }
            return
        }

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
                        // 1. Immediately hide old anchor in 0ms on Back / screen / dialog change -> ZERO ghosting!
                        hideAnchorImmediately()
                        if (!isKeyboardVisible) {
                            // 2. If we already learned this (app + screen + size) before, restore in 0ms!
                            val cachedRect = loadCachedScreenRect(pkg, cls)
                            if (cachedRect != null) {
                                currentAnchorPackage = pkg
                                currentTargetBounds = cachedRect
                                notifyState()
                                // Lightweight verification after transition settles
                                scheduleBoundsSync(150L)
                            } else {
                                syncTargetEditableBounds()
                                scheduleBoundsSync(160L)
                            }
                            // Cold-start safety net for heavy Compose/WebView apps (e.g. Gemini, Antigravity):
                            // only runs if anchor is still null
                            scheduleColdStartFollowUp(pkg, cls, 450L)
                            scheduleColdStartFollowUp(pkg, cls, 950L)
                            scheduleColdStartFollowUp(pkg, cls, 1800L)
                        }
                        return
                    }
                }
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    scheduleBoundsSync(40L)
                }
            }

            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                updateKeyboardVisibility()
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    if (!fastRefreshCachedAnchor()) {
                        hideAnchorImmediately()
                        scheduleBoundsSync(30L)
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    if (!fastRefreshCachedAnchor()) {
                        // Anchor scrolled off-screen or detached -> hide immediately in 0ms, then rescan
                        hideAnchorImmediately()
                        scheduleBoundsSync(80L)
                    }
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!isKeyboardVisible && !isLiveSessionActive) {
                    if (cachedAnchorNode != null) {
                        if (!fastRefreshCachedAnchor()) {
                            hideAnchorImmediately()
                            scheduleBoundsSync(90L)
                        }
                    } else {
                        scheduleBoundsSync(120L)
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
                        scheduleBoundsSync(90L)
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (!isLiveSessionActive) {
                    captureCursorFromNode(event.source, event.packageName?.toString())
                    if (!isKeyboardVisible) {
                        scheduleBoundsSync(45L)
                    }
                }
            }
        }
    }

    private fun scheduleColdStartFollowUp(expectedPkg: String, expectedCls: String?, delayMs: Long) {
        mainHandler.postDelayed({
            if (!isKeyboardVisible &&
                !isLiveSessionActive &&
                currentTargetBounds == null &&
                activeScreenPackage == expectedPkg &&
                (expectedCls == null || activeScreenClass == expectedCls)
            ) {
                syncTargetEditableBounds()
            }
        }, delayMs)
    }

    private fun buildScreenCacheKey(pkg: String?, cls: String?): String? {
        if (pkg.isNullOrBlank() || cls.isNullOrBlank()) return null
        val dm = resources.displayMetrics
        return "$pkg|$cls|${dm.widthPixels}x${dm.heightPixels}"
    }

    private fun loadCachedScreenRect(pkg: String?, cls: String?): Rect? {
        val key = buildScreenCacheKey(pkg, cls) ?: return null
        val raw = rectMemoryCache[key] ?: rectCachePrefs.getString(key, null)?.also {
            rectMemoryCache[key] = it
        } ?: return null
        if (raw == "NONE") return null
        val parts = raw.split(',')
        if (parts.size != 4) return null
        return try {
            val r = Rect(parts[0].toInt(), parts[1].toInt(), parts[2].toInt(), parts[3].toInt())
            if (r.width() >= 48 && r.height() >= 24) r else null
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCachedScreenRect(pkg: String?, cls: String?, rect: Rect?) {
        val key = buildScreenCacheKey(pkg, cls) ?: return
        val value = if (rect != null) "${rect.left},${rect.top},${rect.right},${rect.bottom}" else "NONE"
        val prev = rectMemoryCache[key] ?: rectCachePrefs.getString(key, null)
        if (prev != value) {
            rectMemoryCache[key] = value
            rectCachePrefs.edit().putString(key, value).apply()
        } else if (!rectMemoryCache.containsKey(key)) {
            rectMemoryCache[key] = value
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
        isCurrentAnchorPlaceholder = false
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
            val validRole = if (isCurrentAnchorPlaceholder) {
                cached.isVisibleToUser && cached.isEnabled
            } else {
                cached.isEditable && cached.isVisibleToUser && cached.isEnabled
            }
            if (!cached.refresh() || !validRole) {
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
            windows.any { win ->
                if (win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) return@any false
                val r = Rect()
                win.getBoundsInScreen(r)
                r.height() > 100 && r.width() > 100
            }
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
                // Sync once shortly after dismiss, and a single follow-up after slide-down finishes
                scheduleBoundsSync(40L)
                mainHandler.postDelayed({
                    if (!isKeyboardVisible && !isLiveSessionActive && !fastRefreshCachedAnchor()) {
                        syncTargetEditableBounds()
                    }
                }, 280L)
            }
        }
    }

    private fun syncTargetEditableBounds() {
        if (isKeyboardVisible) {
            hideAnchorImmediately()
            return
        }

        var isPlaceholder = false
        var target = findTargetEditableNode()
        if (target == null) {
            target = findPlaceholderInputNode()
            if (target != null) {
                isPlaceholder = true
            }
        }

        val newBounds: Rect? = if (target != null) {
            val visibleRect = computeVisibleEditableRect(target)
            if (visibleRect != null) {
                clearCachedAnchor()
                cachedAnchorNode = target // retain ownership for <1ms fast-path refresh
                isCurrentAnchorPlaceholder = isPlaceholder
                currentAnchorPackage = target.packageName?.toString()
                currentAnchorViewId = target.viewIdResourceName
                saveCachedScreenRect(activeScreenPackage, activeScreenClass, visibleRect)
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
            saveCachedScreenRect(activeScreenPackage, activeScreenClass, null)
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
        val now = android.os.SystemClock.uptimeMillis()
        if (isLiveSessionActive && (now - lastLiveUpdateMs) < 70L) return

        if (!isLiveSessionActive) {
            if (!beginLiveDictation()) return
        }

        // Fast-path: reuse cachedAnchorNode without full accessibility tree traversal
        val cached = cachedAnchorNode
        val useCached = cached != null && !isCurrentAnchorPlaceholder && try {
            cached.refresh() && cached.isEditable && cached.isVisibleToUser
        } catch (_: Exception) {
            false
        }
        val target = if (useCached) cached!! else (findTargetEditableNode() ?: return)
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
                lastLiveUpdateMs = now
                applySelection(target, newCursorPos)
            }
        } finally {
            if (!useCached) {
                target.recycle()
            }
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
            // If we were anchored on a clickable placeholder bar (e.g. Naver Home green search bar
            // or Gemini's initial prompt pill), tap it first to open the real EditText, then insert!
            val anchorBounds = currentTargetBounds?.let { Rect(it) }
                ?: cachedAnchorNode?.let { computeVisibleEditableRect(it) }
            if (anchorBounds != null && anchorBounds.width() > 0 && anchorBounds.height() > 0) {
                val myGen = ++insertGeneration
                Log.i(TAG, "No real EditText yet; tapping placeholder bar to open input then inserting")
                cachedAnchorNode?.let {
                    try {
                        it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    } catch (_: Exception) {
                    }
                }
                dispatchTapGesture(anchorBounds.centerX().toFloat(), anchorBounds.centerY().toFloat())
                waitForEditableAndInsert(myGen, textToInsert, retriesRemaining = 4)
                return true
            }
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

    private fun waitForEditableAndInsert(gen: Long, textToInsert: String, retriesRemaining: Int) {
        mainHandler.postDelayed({
            if (gen != insertGeneration) return@postDelayed
            val realTarget = findTargetEditableNode()
            if (realTarget != null) {
                realTarget.recycle()
                insertTextAndShowKeyboard(textToInsert)
            } else if (retriesRemaining > 0) {
                waitForEditableAndInsert(gen, textToInsert, retriesRemaining - 1)
            } else {
                Log.w(TAG, "Timed out waiting for real EditText after tapping placeholder bar")
            }
        }, 220L)
    }

    /**
     * Quick-tap passthrough: focuses & clicks (plus tap gesture for WebViews and placeholder search bars)
     * so normal typing opens immediately.
     */
    fun focusEditableAndShowKeyboard(): Boolean {
        val target = findTargetEditableNode()
        if (target == null) {
            val bounds = currentTargetBounds?.let { Rect(it) }
                ?: cachedAnchorNode?.let { computeVisibleEditableRect(it) }
                ?: return false
            cachedAnchorNode?.let {
                try {
                    it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (_: Exception) {
                }
            }
            if (bounds.width() > 0 && bounds.height() > 0) {
                dispatchTapGesture(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            }
            return true
        }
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

    private fun isBrowserApp(pkg: String?): Boolean {
        if (pkg == null) return false
        return pkg == "com.android.chrome" ||
            pkg == "com.sec.android.app.sbrowser" ||
            pkg == "com.naver.whale" ||
            pkg == "org.mozilla.firefox" ||
            pkg == "com.microsoft.emmx"
    }

    private fun isTopBarPrimaryApp(pkg: String?): Boolean {
        if (pkg == null) return false
        return pkg == "com.nhn.android.search" ||
            pkg == "com.google.android.googlequicksearchbox" ||
            isBrowserApp(pkg)
    }

    private fun isBrowserAddressBar(node: AccessibilityNodeInfo, rect: Rect, screenH: Int): Boolean {
        if (rect.top >= (screenH * 0.22f).toInt()) return false
        val vid = node.viewIdResourceName?.lowercase().orEmpty()
        return vid.contains("url_bar") ||
            vid.contains("location_bar") ||
            vid.contains("url_field") ||
            vid.contains("address") ||
            vid.contains("search_box_text")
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
        val activeRootPkg = candidateRoots.firstOrNull()?.packageName?.toString()
        val isBrowser = isBrowserApp(activeRootPkg)
        if (isBrowser) {
            // In browsers (e.g. Antigravity / ChatGPT / web chat), scan bottom-up first so deep
            // bottom chat inputs are found before long conversation transcripts exhaust the budget.
            val reverseBudget = intArrayOf(460)
            for (root in candidateRoots) {
                collectEditables(root, rawEditables, depth = 0, budget = reverseBudget, reverse = true)
                if (reverseBudget[0] <= 0) break
            }
            // Also check top-down lightly so the browser URL bar is still detected on search/home pages
            if (rawEditables.isEmpty()) {
                val topBudget = intArrayOf(180)
                for (root in candidateRoots) {
                    collectEditables(root, rawEditables, depth = 0, budget = topBudget, reverse = false)
                    if (topBudget[0] <= 0) break
                }
            }
        } else {
            val preferReverse = !isTopBarPrimaryApp(activeRootPkg)
            val budget = intArrayOf(600)
            for (root in candidateRoots) {
                collectEditables(root, rawEditables, depth = 0, budget = budget, reverse = preferReverse)
                if (budget[0] <= 0) break
            }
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

        // 3. Initial selection:
        //    - Browsers: prefer in-page input (e.g. Antigravity / web chat box) over the top URL bar!
        //    - Naver / Google Search: prefer topmost search bar.
        //    - Chat / messaging / standalone apps: prefer bottommost visible input.
        if (chosen == null) {
            val activePkg = validEditables.first().first.packageName?.toString()
            val screenH = resources.displayMetrics.heightPixels
            chosen = if (isBrowserApp(activePkg)) {
                val pageInputs = validEditables.filterNot { (node, rect) ->
                    isBrowserAddressBar(node, rect, screenH)
                }
                if (pageInputs.isNotEmpty()) {
                    pageInputs.maxByOrNull { (_, rect) -> rect.bottom }?.first
                } else {
                    validEditables.minByOrNull { (_, rect) -> rect.top }?.first
                }
            } else if (isTopBarPrimaryApp(activePkg)) {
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

    /**
     * Detects non-editable placeholder search/prompt bars (such as Naver Home's green search bar
     * "검색어를 입력해주세요" or Gemini's initial "Gemini에게 물어보기" / "Ask Gemini" bar)
     * so users can press & hold them directly on the very first screen.
     */
    private fun findPlaceholderInputNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val rootPkg = root.packageName?.toString()
        // Skip system launchers and SystemUI where placeholder search bars should not trigger full scans
        if (rootPkg == null ||
            rootPkg == "com.android.systemui" ||
            rootPkg == "com.sec.android.app.launcher" ||
            rootPkg == "com.google.android.apps.nexuslauncher" ||
            rootPkg == packageName
        ) {
            root.recycle()
            return null
        }

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        if (screenW <= 0 || screenH <= 0) {
            root.recycle()
            return null
        }

        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        val budget = intArrayOf(220)
        val reverse = !isTopBarPrimaryApp(rootPkg)
        val minWidth = (screenW * 0.38f).toInt()
        val maxHeight = (screenH * 0.16f).toInt()
        val tmpRect = Rect()

        fun isPlaceholderMatch(node: AccessibilityNodeInfo, rect: Rect): Boolean {
            if (rect.width() < minWidth) return false
            if (rect.height() < 32 || rect.height() > maxHeight) return false

            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString().orEmpty() else ""
            if (text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty()) {
                val combined = "$text $desc $hint".lowercase()
                val hasPromptPhrase =
                    combined.contains("검색어를 입력") ||
                    combined.contains("검색어 입력") ||
                    combined.contains("검색 또는 url") ||
                    combined.contains("주소 또는 검색어") ||
                    combined.contains("gemini에게 물어보기") ||
                    combined.contains("ask gemini") ||
                    combined.contains("무엇이든 물어보세요") ||
                    combined.contains("메시지 입력") ||
                    combined.contains("메시지를 입력") ||
                    combined.contains("ask anything")
                if (hasPromptPhrase) return true
            }

            // Naver Home top search bar fallback by viewIdResourceName
            if (rootPkg == "com.nhn.android.search" && rect.top < (screenH * 0.30f).toInt()) {
                val vid = node.viewIdResourceName?.lowercase().orEmpty()
                if (vid.contains("search") || vid.contains("query") || vid.contains("input")) {
                    if (node.isClickable || rect.width() >= (screenW * 0.50f).toInt()) {
                        return true
                    }
                }
            }
            return false
        }

        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 18 || budget[0] <= 0) return
            budget[0]--

            if (node.isVisibleToUser && node.isEnabled) {
                // Cheap bounds + text match FIRST (0 parent-chain IPC); only call computeVisibleEditableRect on matches!
                node.getBoundsInScreen(tmpRect)
                if (isPlaceholderMatch(node, tmpRect)) {
                    val rect = computeVisibleEditableRect(node)
                    if (rect != null) {
                        candidates.add(AccessibilityNodeInfo.obtain(node) to rect)
                        return
                    }
                }
            }

            val count = node.childCount
            if (reverse) {
                for (i in count - 1 downTo 0) {
                    if (budget[0] <= 0) break
                    val child = node.getChild(i) ?: continue
                    walk(child, depth + 1)
                    child.recycle()
                }
            } else {
                for (i in 0 until count) {
                    if (budget[0] <= 0) break
                    val child = node.getChild(i) ?: continue
                    walk(child, depth + 1)
                    child.recycle()
                }
            }
        }

        walk(root, 0)
        root.recycle()

        if (candidates.isEmpty()) return null

        val chosen = if (isTopBarPrimaryApp(rootPkg)) {
            candidates.minByOrNull { (_, rect) -> rect.top }?.first
        } else {
            candidates.maxByOrNull { (_, rect) -> rect.bottom }?.first
        }
        for ((node, _) in candidates) {
            if (node !== chosen) node.recycle()
        }
        return chosen
    }

    private fun collectEditables(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
        budget: IntArray,
        reverse: Boolean
    ) {
        if (depth > 42 || budget[0] <= 0) return
        budget[0]--
        // IMPORTANT: Do NOT abort descending when a parent container reports isVisibleToUser == false.
        // In Compose (Gemini), WebView/Chrome (Antigravity), and Naver, wrapper ViewGroups often
        // report isVisibleToUser == false while their child EditText/textarea is visible and editable!
        if (node.isEditable && node.isVisibleToUser && node.isEnabled) {
            out.add(AccessibilityNodeInfo.obtain(node))
            // An editable leaf rarely wraps another editable; skip descending into its children
            return
        }
        val count = node.childCount
        if (reverse) {
            for (i in count - 1 downTo 0) {
                if (budget[0] <= 0) break
                val child = node.getChild(i) ?: continue
                collectEditables(child, out, depth + 1, budget, reverse)
                child.recycle()
            }
        } else {
            for (i in 0 until count) {
                if (budget[0] <= 0) break
                val child = node.getChild(i) ?: continue
                collectEditables(child, out, depth + 1, budget, reverse)
                child.recycle()
            }
        }
    }
}
