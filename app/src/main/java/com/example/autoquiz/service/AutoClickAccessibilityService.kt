package com.example.autoquiz.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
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
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()

        return dispatchSingleGesture(gesture)
    }

    /**
     * 无惯性精准滚屏（彻底消除普通快滑导致的惯性翻过头、跳题问题）：
     * - scrollDownContent = true ：浏览下方新题目（手指从下往上缓慢拖动 dyPx 像素）
     * - scrollDownContent = false：回扫上方已过题目（手指从上往下缓慢拖动 dyPx 像素）
     * 拖动结束后手指在终点静止停顿 holdMs（160ms）再抬起，清空 Android VelocityTracker 速度，实现“拖多少滚多少”。
     */
    suspend fun performPrecisionScroll(
        screenWidth: Int,
        screenHeight: Int,
        dyPx: Float,
        scrollDownContent: Boolean,
        dragDurationMs: Long = 560L,
        holdMs: Long = 160L
    ): Boolean {
        val safeMaxDy = screenHeight * 0.56f
        val clampedDy = abs(dyPx).coerceIn(screenHeight * 0.14f, safeMaxDy)
        val cx = screenWidth * 0.46f + Random.nextInt(-10, 11)
        val endX = cx + Random.nextInt(-4, 5)

        val startY: Float
        val endY: Float
        if (scrollDownContent) {
            // 手指从下往上拖，看下面的题
            startY = (screenHeight * 0.78f).coerceAtMost(screenHeight - 120f)
            endY = (startY - clampedDy).coerceAtLeast(screenHeight * 0.16f)
        } else {
            // 手指从上往下拖，回扫上面的题
            startY = (screenHeight * 0.24f).coerceAtLeast(160f)
            endY = (startY + clampedDy).coerceAtMost(screenHeight * 0.84f)
        }

        val movePath = Path().apply {
            moveTo(cx, startY)
            lineTo(endX, endY)
        }
        val moveStroke = GestureDescription.StrokeDescription(movePath, 0L, dragDurationMs, true)
        val moveGesture = GestureDescription.Builder().addStroke(moveStroke).build()

        val moved = dispatchSingleGesture(moveGesture)
        if (!moved) return false

        // 终点静止停顿 160ms 后抬手，彻底消除惯性 Fling
        val holdPath = Path().apply {
            moveTo(endX, endY)
        }
        val holdStroke = moveStroke.continueStroke(holdPath, 0L, holdMs, false)
        val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
        return dispatchSingleGesture(holdGesture)
    }

    suspend fun performSwipeUp(
        screenWidth: Int,
        screenHeight: Int,
        startRatio: Float = 0.72f,
        endRatio: Float = 0.30f,
        durationMs: Long = 520L
    ): Boolean {
        val dy = screenHeight * (startRatio - endRatio)
        return performPrecisionScroll(screenWidth, screenHeight, dy, scrollDownContent = true, dragDurationMs = durationMs)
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

    /**
     * 检查指定 Y 区间内的填空/简答输入框是否已经填写了有效内容（排除 hint 占位提示词）。
     */
    fun hasFilledTextInRange(minY: Float, maxY: Float): Boolean {
        val root = rootInActiveWindow ?: return false
        val editableNodes = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectEditableNodesInRange(root, minY, maxY, editableNodes)
        if (editableNodes.isEmpty()) return false

        val placeholders = setOf("请输入", "请输入答案", "请填写", "在此输入", "输入答案", "请作答")
        var filledCount = 0
        for ((node, _) in editableNodes) {
            val txt = node.text?.toString()?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString()?.trim().orEmpty()
            } else {
                ""
            }
            val isPlaceholder = txt.isEmpty() ||
                (hint.isNotEmpty() && txt == hint) ||
                placeholders.any { txt == it || txt.startsWith("请输入第") }
            if (!isPlaceholder) {
                filledCount++
            }
        }
        return filledCount == editableNodes.size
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

    /**
     * 通过无障碍节点树直接查找「下一题」按钮坐标（双保险：兼容原生按钮与 WebView DOM 节点，绝不误触答题卡/上一题）。
     */
    fun findNextButtonPoint(screenWidth: Int, screenHeight: Int): PointF? {
        val root = rootInActiveWindow ?: return null
        val candidates = mutableListOf<Rect>()
        collectNextButtonRects(root, screenWidth, screenHeight, candidates)
        // 优先取最靠右且最靠下的候选节点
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
