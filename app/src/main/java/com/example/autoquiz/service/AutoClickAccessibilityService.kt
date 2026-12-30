package com.example.autoquiz.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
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

    suspend fun performTap(x: Float, y: Float, maxW: Float = 10000f, maxH: Float = 10000f): Boolean {
        val offsetX = (x + Random.nextInt(-6, 7)).coerceIn(2f, (maxW - 2f).coerceAtLeast(2f))
        val offsetY = (y + Random.nextInt(-6, 7)).coerceIn(2f, (maxH - 2f).coerceAtLeast(2f))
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

    suspend fun performSwipeUp(
        screenWidth: Int,
        screenHeight: Int,
        startRatio: Float = 0.72f,
        endRatio: Float = 0.30f,
        durationMs: Long = 420L
    ): Boolean {
        val cx = screenWidth * 0.45f
        val startY = screenHeight * startRatio
        val endY = screenHeight * endRatio
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx + Random.nextInt(-12, 13), endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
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
    ): Int = fillTextFieldsInRange(answers, fallbackPoints, 0f, Float.MAX_VALUE)

    suspend fun fillTextFieldsInRange(
        answers: List<String>,
        fallbackPoints: List<PointF>,
        minY: Float,
        maxY: Float
    ): Int {
        if (answers.isEmpty()) return 0
        val root = rootInActiveWindow ?: return 0
        val editableNodes = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectEditableNodesInRange(root, minY, maxY, editableNodes)
        editableNodes.sortBy { it.second }

        var filledCount = 0
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        for (index in answers.indices) {
            val text = answers[index]
            val targetNode = editableNodes.getOrNull(index)?.first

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

    private fun collectEditableNodesInRange(
        node: AccessibilityNodeInfo?,
        minY: Float,
        maxY: Float,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>
    ) {
        if (node == null) return
        val className = node.className?.toString().orEmpty()
        val isEditable = node.isEditable ||
            className.contains("EditText") ||
            (node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })

        if (isEditable && node.isVisibleToUser) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val cy = rect.centerY().toFloat()
            if (cy in minY..maxY) {
                out.add(node to rect.centerY())
            }
        }
        for (i in 0 until node.childCount) {
            collectEditableNodesInRange(node.getChild(i), minY, maxY, out)
        }
    }
}
