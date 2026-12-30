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
import kotlin.math.abs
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
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()

        return dispatchSingleGesture(gesture)
    }

    /**
     * 稳定低惯性单笔画精准滚屏：
     * - 采用标准单笔画 StrokeDescription（兼容所有 Android 版本与 WebView，杜绝两段续接手势被系统取消）；
     * - 按设备屏幕密度将拖动速度控制在约 210 dp/s，抬手惯性滑行仅约 12~15 dp（不足 2% 屏高），稳定滚屏且不翻过头；
     * - 若主触摸列偶发被取消，自动偏移 X 坐标重试一次。
     */
    suspend fun performPrecisionScroll(
        screenWidth: Int,
        screenHeight: Int,
        dyPx: Float,
        scrollDownContent: Boolean,
        targetSpeedDpPerSec: Float = 210f
    ): Boolean {
        val density = resources.displayMetrics.density.coerceAtLeast(1.5f)
        val safeMaxDy = screenHeight * 0.48f
        val clampedDy = abs(dyPx).coerceIn(screenHeight * 0.16f, safeMaxDy)
        val dyDp = clampedDy / density
        val durationMs = ((dyDp / targetSpeedDpPerSec) * 1000f).toLong().coerceIn(720L, 1550L)

        val ok = dispatchLinearDrag(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            clampedDy = clampedDy,
            scrollDownContent = scrollDownContent,
            xRatio = 0.48f,
            durationMs = durationMs
        )
        if (ok) return true

        delay(180)
        return dispatchLinearDrag(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            clampedDy = clampedDy,
            scrollDownContent = scrollDownContent,
            xRatio = 0.62f,
            durationMs = durationMs
        )
    }

    private suspend fun dispatchLinearDrag(
        screenWidth: Int,
        screenHeight: Int,
        clampedDy: Float,
        scrollDownContent: Boolean,
        xRatio: Float,
        durationMs: Long
    ): Boolean {
        val cx = (screenWidth * xRatio + Random.nextInt(-8, 9)).coerceIn(40f, screenWidth - 40f)
        val endX = (cx + Random.nextInt(-3, 4)).coerceIn(40f, screenWidth - 40f)

        val startY: Float
        val endY: Float
        if (scrollDownContent) {
            startY = (screenHeight * 0.76f).coerceAtMost(screenHeight - 140f)
            endY = (startY - clampedDy).coerceAtLeast(screenHeight * 0.18f)
        } else {
            startY = (screenHeight * 0.25f).coerceAtLeast(180f)
            endY = (startY + clampedDy).coerceAtMost(screenHeight * 0.82f)
        }

        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchSingleGesture(gesture)
    }

    suspend fun performSwipeUp(
        screenWidth: Int,
        screenHeight: Int,
        startRatio: Float = 0.72f,
        endRatio: Float = 0.34f
    ): Boolean {
        val dy = screenHeight * (startRatio - endRatio)
        return performPrecisionScroll(screenWidth, screenHeight, dy, scrollDownContent = true)
    }

    private suspend fun dispatchSingleGesture(gesture: GestureDescription): Boolean {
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

    private fun isNodeEffectivelyEmpty(node: AccessibilityNodeInfo): Boolean {
        if (node.isShowingHintText) return true
        val rawTxt = node.text?.toString().orEmpty()
        val txt = rawTxt
            .replace(Regex("[\u200B-\u200D\uFEFF\u00A0\\s]"), "")
            .trim()
        if (txt.isEmpty()) return true

        val hint = node.hintText?.toString()
            ?.replace(Regex("[\u200B-\u200D\uFEFF\u00A0\\s]"), "")
            ?.trim()
            .orEmpty()
        if (hint.isNotEmpty() && txt == hint) return true

        val placeholderRegex = Regex(
            "^(?:请输入.*|请填写.*|点击输入.*|在此输入.*|在这里输入.*|输入答案.*|输入内容.*|请作答.*|作答区.*|第[0-9一二三四五六七八九十]+空[:：]?|答[:：]?)$"
        )
        return placeholderRegex.matches(txt)
    }

    fun hasFilledTextInRange(minY: Float, maxY: Float): Boolean {
        val root = rootInActiveWindow ?: return false
        val editableNodes = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectEditableNodesInRange(root, minY, maxY, editableNodes)
        if (editableNodes.isEmpty()) return false
        return editableNodes.all { (node, _) -> !isNodeEffectivelyEmpty(node) }
    }

    fun hasEmptyEditableFieldInRange(minY: Float, maxY: Float): Boolean {
        val root = rootInActiveWindow ?: return false
        val editableNodes = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectEditableNodesInRange(root, minY, maxY, editableNodes)
        if (editableNodes.isEmpty()) return false
        return editableNodes.any { (node, _) -> isNodeEffectivelyEmpty(node) }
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

    fun findNextButtonPoint(screenWidth: Int, screenHeight: Int): PointF? {
        val root = rootInActiveWindow ?: return null
        val candidates = mutableListOf<Rect>()
        collectNextButtonRects(root, screenWidth, screenHeight, candidates)
        val best = candidates.maxWithOrNull(compareBy<Rect>({ it.centerX() }, { it.centerY() })) ?: return null
        return PointF(best.exactCenterX(), best.exactCenterY())
    }

    private fun collectNextButtonRects(
        node: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int,
        out: MutableList<Rect>
    ) {
        if (node == null) return
        if (node.isVisibleToUser) {
            val label = (node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty()).trim()
            if (label.isNotEmpty() &&
                label.contains("下一题") &&
                !label.contains("上一题") &&
                !label.contains("答题卡") &&
                label.length <= 10
            ) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 20 && r.height() > 20 &&
                    r.centerX() > screenWidth * 0.45f &&
                    r.centerY() in (screenHeight * 0.25f).toInt()..(screenHeight * 0.96f).toInt()
                ) {
                    out.add(r)
                }
            }
        }
        for (i in 0 until node.childCount) {
            collectNextButtonRects(node.getChild(i), screenWidth, screenHeight, out)
        }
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
