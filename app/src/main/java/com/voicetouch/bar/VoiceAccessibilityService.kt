package com.voicetouch.bar

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
 * 2. Remembering the exact last cursor position when the user edits text and dismisses the keyboard.
 * 3. Inserting recognized speech at the remembered cursor position and immediately popping up
 *    the active system keyboard (Samsung / Google) for quick editing.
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

        private var keyboardListener: ((Boolean) -> Unit)? = null

        fun setKeyboardVisibilityListener(listener: ((Boolean) -> Unit)?) {
            keyboardListener = listener
            listener?.invoke(isKeyboardVisible)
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "VoiceAccessibilityService connected")
        updateKeyboardVisibility()
    }

    override fun onDestroy() {
        super.onDestroy()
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
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                captureCursorFromEvent(event)
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                captureCursorFromNode(event.source, event.packageName?.toString())
            }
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
                // Keyboard just dismissed: snapshot current focused editable cursor before focus clears
                snapshotFocusedEditableCursor()
            }
            isKeyboardVisible = imeNowVisible
            Log.d(TAG, "Keyboard visibility changed -> $imeNowVisible (savedCursor=$savedCursorStart..$savedCursorEnd)")
            mainHandler.post {
                keyboardListener?.invoke(imeNowVisible)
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
                    Log.d(TAG, "Snapshotted cursor on IME hide: $savedCursorStart..$savedCursorEnd pkg=$lastPackageName id=$lastViewId")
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
     * Inserts [spokenText] at the remembered cursor position in the active app's input box,
     * then immediately focuses & clicks the input box so Samsung/Google Keyboard opens for editing.
     */
    fun insertTextAndShowKeyboard(spokenText: String): Boolean {
        val textToInsert = spokenText.trim()
        if (textToInsert.isEmpty()) return false

        val target = findTargetEditableNode()
        if (target == null) {
            Log.w(TAG, "No editable input node found on screen")
            return false
        }

        try {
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

            // Add a space automatically if inserting directly after a non-space character
            val needsLeadingSpace = rawStart > 0 &&
                !currentText[rawStart - 1].isWhitespace() &&
                !textToInsert.first().isWhitespace()
            val finalInsertion = if (needsLeadingSpace) " $textToInsert" else textToInsert

            val newText = buildString {
                append(currentText.substring(0, rawStart))
                append(finalInsertion)
                append(currentText.substring(rawEnd))
            }
            val newCursorPos = rawStart + finalInsertion.length

            // Focus the field first
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
            }
            var inserted = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)

            if (!inserted) {
                // Fallback for WebViews / custom editors that reject ACTION_SET_TEXT
                inserted = pasteFallback(target, finalInsertion, rawStart, rawEnd)
            }

            // Save new cursor position
            lastPackageName = targetPkg
            lastViewId = targetId
            savedCursorStart = newCursorPos
            savedCursorEnd = newCursorPos
            hasSavedCursor = true

            // Trigger Samsung / Google system keyboard by focusing & clicking the input box
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            applySelection(target, newCursorPos)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    softKeyboardController.showMode = SHOW_MODE_AUTO
                } catch (_: Exception) {
                }
            }

            // Re-apply exact cursor position slightly after click opens IME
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

            Log.i(TAG, "Inserted text len=${finalInsertion.length} at $rawStart..$rawEnd -> cursor=$newCursorPos (ok=$inserted)")
            return inserted
        } finally {
            target.recycle()
        }
    }

    /**
     * Quick-tap fallback: focus the bottom/last editable field and pop up Samsung/Google keyboard.
     */
    fun focusEditableAndShowKeyboard(): Boolean {
        val target = findTargetEditableNode() ?: return false
        return try {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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
                }, 140L)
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
        // 1. Currently input-focused editable node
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

        // 2. Collect editable nodes from active application windows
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

        // Priority A: Exact match with last saved package + viewId
        var chosen: AccessibilityNodeInfo? = null
        if (lastPackageName != null && lastViewId != null) {
            chosen = editables.firstOrNull {
                it.packageName?.toString() == lastPackageName &&
                    it.viewIdResourceName == lastViewId
            }
        }

        // Priority B: Bottom-most visible editable node on screen (standard chat input bar position)
        if (chosen == null) {
            chosen = editables.maxByOrNull { node ->
                val rect = Rect()
                node.getBoundsInScreen(rect)
                rect.bottom
            }
        }

        // Recycle all nodes except the chosen one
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
