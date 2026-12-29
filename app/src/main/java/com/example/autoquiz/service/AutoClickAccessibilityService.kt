package com.example.autoquiz.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.random.Random

class AutoClickAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AutoClickAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    suspend fun performTap(x: Float, y: Float): Boolean {
        val offsetX = (x + Random.nextInt(-8, 9)).coerceAtLeast(1f)
        val offsetY = (y + Random.nextInt(-8, 9)).coerceAtLeast(1f)
        val path = Path().apply { moveTo(offsetX, offsetY) }
        val duration = Random.nextLong(65L, 115L)
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()

        return suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!dispatched && cont.isActive) cont.resume(false)
        }
    }

    suspend fun performSwipeUp(screenWidth: Int, screenHeight: Int): Boolean {
        val cx = screenWidth * 0.5f
        val startY = screenHeight * 0.72f
        val endY = screenHeight * 0.30f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx + Random.nextInt(-15, 16), endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 380L))
            .build()

        return suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!dispatched && cont.isActive) cont.resume(false)
        }
    }

    suspend fun fillTextFields(
        answers: List<String>,
        fallbackPoints: List<PointF>
    ): Int {
        if (answers.isEmpty()) return 0
        val root = rootInActiveWindow ?: return 0
        val editableNodes = mutableListOf<AccessibilityNodeInfo>()
        collectEditableNodes(root, editableNodes)

        var filledCount = 0
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        for (index in answers.indices) {
            val text = answers[index]
            val targetNode = editableNodes.getOrNull(index)

            if (targetNode != null) {
                targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                delay(180)

                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val directSuccess = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

                if (directSuccess) {
                    filledCount++
                } else {
                    clipboard.setPrimaryClip(ClipData.newPlainText("quiz_answer", text))
                    delay(120)
                    if (targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                        filledCount++
                    }
                }
                delay(280)
            } else {
                val pt = fallbackPoints.getOrNull(index)
                if (pt != null) {
                    performTap(pt.x, pt.y)
                    delay(350)
                    clipboard.setPrimaryClip(ClipData.newPlainText("quiz_answer", text))
                    val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    if (focused?.performAction(AccessibilityNodeInfo.ACTION_PASTE) == true) {
                        filledCount++
                    }
                    delay(280)
                }
            }
        }
        return filledCount
    }

    private fun collectEditableNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (node == null) return
        val className = node.className?.toString().orEmpty()
        val isEditable = node.isEditable ||
            className.contains("EditText") ||
            (node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })

        if (isEditable && node.isVisibleToUser) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            collectEditableNodes(node.getChild(i), out)
        }
    }
}
