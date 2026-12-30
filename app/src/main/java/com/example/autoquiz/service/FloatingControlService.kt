package com.example.autoquiz.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.example.autoquiz.R
import com.example.autoquiz.core.LlmClient
import com.example.autoquiz.core.OcrLayoutParser
import com.example.autoquiz.core.ScreenCapturer
import com.example.autoquiz.data.ConfigStore
import com.example.autoquiz.model.AiAnswer
import com.example.autoquiz.model.ModelConfig
import com.example.autoquiz.model.ParsedScreen
import com.example.autoquiz.model.QuestionBlock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class FloatingControlService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "auto_quiz_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private enum class LoopMode { NONE, SCROLL_DOWN, PAGE_NEXT }

    private data class BatchApplyResult(
        val summary: String,
        val succeededIds: Set<String>
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var windowManager: WindowManager
    private lateinit var configStore: ConfigStore
    private val capturer = ScreenCapturer()
    private val ocrParser = OcrLayoutParser()
    private val llmClient = LlmClient()

    private var realScreenWidth = 1080
    private var realScreenHeight = 2400

    private var floatingContainer: FrameLayout? = null
    private var expandedPanel: LinearLayout? = null
    private var collapsedPill: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var statusDot: View? = null
    private var miniStatusDot: View? = null
    private var statusTextView: TextView? = null
    private var scrollBtn: TextView? = null
    private var pageBtn: TextView? = null
    private var copyBtn: TextView? = null
    private var lastGeneratedTextAnswer: String = ""

    private var runJob: Job? = null
    private var activeLoopMode = LoopMode.NONE

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        configStore = ConfigStore(this)
        updateRealScreenSize()
        startAsForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode == Activity.RESULT_OK && resultData != null) {
            updateRealScreenSize()
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = runCatching { mpm.getMediaProjection(resultCode, resultData) }.getOrNull()
            if (projection != null) {
                capturer.start(
                    projection = projection,
                    width = realScreenWidth,
                    height = realScreenHeight,
                    dpi = resources.configuration.densityDpi,
                    onStopped = {
                        serviceScope.launch(Dispatchers.Main) {
                            Toast.makeText(this@FloatingControlService, "录屏授权已结束，悬浮窗已关闭", Toast.LENGTH_SHORT).show()
                            stopSelf()
                        }
                    }
                )
                isRunning = true
                if (floatingContainer == null) {
                    setupFloatingWindow()
                }
                return START_NOT_STICKY
            }
        }

        if (floatingContainer == null) {
            Toast.makeText(this, "截屏授权无效，请重试", Toast.LENGTH_SHORT).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun updateRealScreenSize() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            realScreenWidth = bounds.width()
            realScreenHeight = bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            realScreenWidth = dm.widthPixels
            realScreenHeight = dm.heightPixels
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dpf(value: Float): Float = value * resources.displayMetrics.density

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "AI 答题悬浮窗服务", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(channel)

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AI 答题助手运行中")
            .setContentText("悬浮控制面板已就绪，切到题目页即可开始")
            .setSmallIcon(R.drawable.ic_stat_quiz)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingWindow() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(14)
            y = dp(110)
        }
        layoutParams = params

        val container = FrameLayout(this)

        // ========== 1. 展开态：深色毛玻璃卡片 ==========
        val expanded = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            elevation = dpf(8f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC131B29"))
                cornerRadius = dpf(18f)
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(6)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#10B981"))
            }
        }
        statusDot = dot

        val titleTv = TextView(this).apply {
            text = "AI 答题助手"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val collapseIcon = createMiniIconButton("—", "#334155") {
            toggleCollapsed(true)
        }
        val closeIcon = createMiniIconButton("×", "#7F1D1D") {
            stopSelf()
        }

        headerRow.addView(dot)
        headerRow.addView(titleTv)
        headerRow.addView(collapseIcon)
        headerRow.addView(closeIcon)

        val statusTv = TextView(this).apply {
            text = "就绪 · 选「单步」或「滚屏」开始"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1AFFFFFF"))
                cornerRadius = dpf(10f)
            }
            layoutParams = LinearLayout.LayoutParams(dp(244), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            }
        }
        statusTextView = statusTv

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dp(244), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val stepBtn = createPillButton("单步答题", "#2563EB", marginEndDp = 6) {
            stopLoop()
            runSingleStep()
        }

        val scrollModeBtn = createPillButton("滚屏连答", "#059669", marginEndDp = 6) {
            if (activeLoopMode == LoopMode.SCROLL_DOWN) stopLoop() else startScrollLoop()
        }
        scrollBtn = scrollModeBtn

        val pageModeBtn = createPillButton("翻页连答", "#7C3AED", marginEndDp = 0) {
            if (activeLoopMode == LoopMode.PAGE_NEXT) stopLoop() else startPageLoop()
        }
        pageBtn = pageModeBtn

        modeRow.addView(stepBtn)
        modeRow.addView(scrollModeBtn)
        modeRow.addView(pageModeBtn)

        val copyAnswerBtn = TextView(this).apply {
            text = "复制最新简答 / 填空答案"
            textSize = 11.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#334155"))
                cornerRadius = dpf(10f)
            }
            layoutParams = LinearLayout.LayoutParams(dp(244), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
            visibility = View.GONE
            setOnClickListener {
                if (lastGeneratedTextAnswer.isNotBlank()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ai_answer", lastGeneratedTextAnswer))
                    Toast.makeText(this@FloatingControlService, "已复制答案到剪贴板", Toast.LENGTH_SHORT).show()
                }
            }
        }
        copyBtn = copyAnswerBtn

        expanded.addView(headerRow)
        expanded.addView(statusTv)
        expanded.addView(modeRow)
        expanded.addView(copyAnswerBtn)
        expandedPanel = expanded

        // ========== 2. 收起态：轻巧悬浮胶囊 ==========
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = dpf(6f)
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6131B29"))
                cornerRadius = dpf(24f)
                setStroke(dp(1), Color.parseColor("#4D60A5FA"))
            }
        }

        val miniDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#10B981"))
            }
        }
        miniStatusDot = miniDot

        val pillLabel = TextView(this).apply {
            text = "AI 答题"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
        }
        pill.addView(miniDot)
        pill.addView(pillLabel)
        collapsedPill = pill

        container.addView(expanded)
        container.addView(pill)
        floatingContainer = container

        attachDragListener(headerRow, container, params, onTap = null)
        attachDragListener(pill, container, params, onTap = { toggleCollapsed(false) })

        runCatching { windowManager.addView(container, params) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        target: View,
        rootView: View,
        params: WindowManager.LayoutParams,
        onTap: (() -> Unit)?
    ) {
        var initX = 0
        var initY = 0
        var downX = 0f
        var downY = 0f
        var moved = false

        target.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        moved = true
                        val maxX = (realScreenWidth - dp(70)).coerceAtLeast(0)
                        val maxY = (realScreenHeight - dp(80)).coerceAtLeast(0)
                        params.x = (initX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (initY + dy.toInt()).coerceIn(dp(28), maxY)
                        runCatching { windowManager.updateViewLayout(rootView, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && onTap != null) onTap()
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleCollapsed(collapse: Boolean) {
        expandedPanel?.visibility = if (collapse) View.GONE else View.VISIBLE
        collapsedPill?.visibility = if (collapse) View.VISIBLE else View.GONE
    }

    private fun createMiniIconButton(symbol: String, bgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(bgHex))
            }
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginStart = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createPillButton(label: String, bgHex: String, marginEndDp: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dpf(11f)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(marginEndDp)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun stylePillButton(btn: TextView?, label: String, bgHex: String) {
        btn?.text = label
        (btn?.background as? GradientDrawable)?.setColor(Color.parseColor(bgHex))
    }

    private fun setIndicatorColor(hex: String) {
        val color = Color.parseColor(hex)
        (statusDot?.background as? GradientDrawable)?.setColor(color)
        (miniStatusDot?.background as? GradientDrawable)?.setColor(color)
    }

    /**
     * 临时切换悬浮窗触摸穿透（FLAG_NOT_TOUCHABLE）：
     * 在执行自动点击选项或滚屏拖动时短暂穿透，确保即使选项刚好被悬浮窗盖住，点击也能 100% 精准穿透到下方题目，
     * 绝不会被悬浮窗拦下，也不会误点到面板自己的“暂停/关闭”按钮。
     */
    private fun setOverlayTouchable(touchable: Boolean) {
        val container = floatingContainer ?: return
        val params = layoutParams ?: return
        if (touchable) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            container.alpha = 1.0f
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            container.alpha = 0.32f
        }
        runCatching { windowManager.updateViewLayout(container, params) }
    }

    private suspend fun performPassthroughTap(
        acc: AutoClickAccessibilityService,
        x: Float,
        y: Float
    ): Boolean {
        setOverlayTouchable(false)
        delay(45)
        return try {
            acc.performTap(x, y, realScreenWidth.toFloat(), realScreenHeight.toFloat())
        } finally {
            setOverlayTouchable(true)
        }
    }

    private suspend fun performPassthroughScroll(
        acc: AutoClickAccessibilityService,
        dyPx: Float,
        scrollDownContent: Boolean,
        targetSpeedDpPerSec: Float = 210f
    ): Boolean {
        setOverlayTouchable(false)
        delay(40)
        return try {
            acc.performPrecisionScroll(
                screenWidth = realScreenWidth,
                screenHeight = realScreenHeight,
                dyPx = dyPx,
                scrollDownContent = scrollDownContent,
                targetSpeedDpPerSec = targetSpeedDpPerSec
            )
        } finally {
            setOverlayTouchable(true)
        }
    }

    private fun stopLoop(resetIndicator: Boolean = true) {
        activeLoopMode = LoopMode.NONE
        runJob?.cancel()
        setOverlayTouchable(true)
        stylePillButton(scrollBtn, "滚屏连答", "#059669")
        stylePillButton(pageBtn, "翻页连答", "#7C3AED")
        if (resetIndicator) {
            setIndicatorColor("#10B981")
        }
    }

    private fun isBlockAnsweredOnScreen(
        acc: AutoClickAccessibilityService,
        block: QuestionBlock
    ): Boolean {
        if (block.isVisuallyAnswered) return true
        val isTextType = block.detectedTypeHint == "填空题" || block.detectedTypeHint == "简答题"
        if (isTextType && acc.hasFilledTextInRange(block.topY - 40f, block.bottomY + 260f)) {
            return true
        }
        return false
    }

    /**
     * 单步答题：只解答当前屏幕内完整且未做过的题目，不自动滚屏或翻页
     */
    private fun runSingleStep() {
        runJob?.cancel()
        runJob = serviceScope.launch {
            val acc = AutoClickAccessibilityService.instance
            if (acc == null) {
                setIndicatorColor("#F59E0B")
                updateStatus("无障碍服务未开启，请先在主界面授权")
                return@launch
            }
            val config = configStore.load()
            if (config.apiKey.isBlank()) {
                setIndicatorColor("#F59E0B")
                updateStatus("未配置 API Key，请返回主界面填写")
                return@launch
            }

            setIndicatorColor("#3B82F6")
            updateStatus("正在截屏识别...")
            val bitmap = captureWithoutOverlay() ?: run {
                setIndicatorColor("#EF4444")
                updateStatus("截屏失败，请重试或重新授权录屏")
                return@launch
            }

            try {
                val parsed = withContext(Dispatchers.Default) { ocrParser.parse(bitmap) }
                val completeBlocks = parsed.blocks.filter { it.isLikelyComplete }

                if (parsed.blocks.size > 1 && completeBlocks.isNotEmpty()) {
                    val skipped = mutableListOf<String>()
                    val targets = mutableListOf<QuestionBlock>()
                    for (b in completeBlocks) {
                        if (config.skipAnswered && isBlockAnsweredOnScreen(acc, b)) {
                            skipped.add(b.questionNumber?.let { "${it}题" } ?: b.id)
                        } else {
                            targets.add(b)
                        }
                    }

                    if (targets.isEmpty()) {
                        setIndicatorColor("#10B981")
                        updateStatus("本屏 ${skipped.joinToString(",")} 均已做过，已自动跳过")
                    } else {
                        val modeTag = if (config.enableVision) "识图" else "文本"
                        updateStatus("单步请求 ${targets.size} 题 ($modeTag)...")
                        val answers = llmClient.solveBatch(config, targets, if (config.enableVision) bitmap else null)
                        val batchRes = applyBatchAnswers(acc, targets, answers)
                        val skipHint = if (skipped.isNotEmpty()) " | 跳过已做:${skipped.joinToString(",")}" else ""
                        setIndicatorColor("#10B981")
                        updateStatus("单步完成 · ${batchRes.summary}$skipHint")
                    }
                } else {
                    val firstBlock = parsed.blocks.firstOrNull()
                    if (config.skipAnswered && firstBlock != null && isBlockAnsweredOnScreen(acc, firstBlock)) {
                        setIndicatorColor("#10B981")
                        updateStatus("检测到本题已作答，已自动跳过")
                    } else {
                        executeSingleQuestionOnBitmap(acc, config, bitmap, parsed, autoNext = false)
                        setIndicatorColor("#10B981")
                    }
                }
            } catch (e: Exception) {
                setIndicatorColor("#EF4444")
                updateStatus("异常：${e.message?.take(60)}")
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * 智能滚屏连答 v1.3：
     * - 阶段一（向下作答）：无惯性精准拖动 + 基于题块位置动态计算滚动距离（绝不翻过头）+ 视觉/输入检测自动跳过已做题；
     * - 阶段二（回扫查漏）：到达底部后自动温和向上回扫全卷，复检每一道题的真实作答状态，发现漏题或未点中立即补答。
     */
    private fun startScrollLoop() {
        stopLoop()
        activeLoopMode = LoopMode.SCROLL_DOWN
        stylePillButton(scrollBtn, "暂停滚屏", "#EA580C")
        setIndicatorColor("#3B82F6")

        runJob = serviceScope.launch {
            val acc = AutoClickAccessibilityService.instance
            if (acc == null) {
                updateStatus("无障碍服务未开启，请先在主界面授权")
                setIndicatorColor("#F59E0B")
                stopLoop(resetIndicator = false)
                return@launch
            }
            val config = configStore.load()
            if (config.apiKey.isBlank()) {
                updateStatus("未配置 API Key，请返回主界面填写")
                setIndicatorColor("#F59E0B")
                stopLoop(resetIndicator = false)
                return@launch
            }

            val handledBlocks = mutableListOf<QuestionBlock>()
            var answeredCount = 0
            var skippedCount = 0
            var repairedCount = 0

            var lastFullText = ""
            var staleScrollCount = 0
            var phase1ScrollCount = 0
            var phase1Failed = false

            // ==================== 阶段一：向下自适应滚屏作答 ====================
            while (isActive && activeLoopMode == LoopMode.SCROLL_DOWN) {
                updateStatus("扫描中 · 已答 $answeredCount / 跳过已做 $skippedCount ...")
                val bitmap = captureWithoutOverlay()
                if (bitmap == null) {
                    updateStatus("截屏失败，已暂停滚屏")
                    setIndicatorColor("#EF4444")
                    phase1Failed = true
                    break
                }

                var phase1Done = false
                try {
                    val parsed = withContext(Dispatchers.Default) { ocrParser.parse(bitmap) }

                    if (isHighlySimilar(lastFullText, parsed.fullText)) {
                        staleScrollCount++
                    } else {
                        staleScrollCount = 0
                    }

                    val atBottom = staleScrollCount >= 1
                    val targets = mutableListOf<QuestionBlock>()
                    val pendingIncomplete = mutableListOf<QuestionBlock>()
                    val justSkippedLabels = mutableListOf<String>()

                    for (block in parsed.blocks) {
                        val alreadyInSession = isBlockAlreadySolved(block, handledBlocks)
                        val answeredOnScreen = config.skipAnswered && isBlockAnsweredOnScreen(acc, block)

                        if (answeredOnScreen) {
                            if (!alreadyInSession) {
                                // 若为顶部残缺无题号块（通常是上一屏已做题滑出一半的残尾），静默跳过，不污染已答记录也不虚增计数
                                val isTopFragment = block.questionNumber == null &&
                                    handledBlocks.any { prev ->
                                        block.stemSignature.length >= 6 &&
                                            prev.stemSignature.contains(block.stemSignature.take(10))
                                    }
                                if (!isTopFragment) {
                                    if (block.questionNumber != null || block.stemSignature.length >= 12) {
                                        handledBlocks.add(block)
                                    }
                                    skippedCount++
                                    justSkippedLabels.add(block.questionNumber?.let { "${it}题" } ?: block.id)
                                }
                            }
                            continue
                        }

                        if (alreadyInSession) continue

                        val canAnswerAtEdge = (atBottom || parsed.blocks.size == 1) &&
                            (block.optionPoints.size >= 2 ||
                                block.detectedTypeHint == "填空题" ||
                                block.detectedTypeHint == "简答题")

                        if (block.isLikelyComplete || canAnswerAtEdge) {
                            targets.add(block)
                        } else {
                            pendingIncomplete.add(block)
                        }
                    }

                    if (targets.isNotEmpty()) {
                        val modeTag = if (config.enableVision) "识图" else "文本"
                        val labels = targets.joinToString(",") { it.questionNumber?.let { n -> "第${n}题" } ?: it.id }
                        updateStatus("请求($modeTag)：$labels ...")

                        val answers = llmClient.solveBatch(
                            config,
                            targets,
                            if (config.enableVision) bitmap else null
                        )
                        val batchRes = applyBatchAnswers(acc, targets, answers)
                        val succeededTargets = targets.filter { it.id.uppercase() in batchRes.succeededIds }
                        handledBlocks.addAll(succeededTargets)
                        answeredCount += succeededTargets.size
                        val skipNote = if (justSkippedLabels.isNotEmpty()) " 跳过:${justSkippedLabels.joinToString(",")}" else ""
                        updateStatus("已答 $answeredCount / 跳 $skippedCount · ${batchRes.summary}$skipNote")
                        delay(420)
                    } else if (justSkippedLabels.isNotEmpty()) {
                        updateStatus("跳过已做：${justSkippedLabels.joinToString(",")} · 累计跳过 $skippedCount")
                        delay(260)
                    }

                    val reachedEnd = staleScrollCount >= 2 ||
                        (parsed.hasBottomAnchor && pendingIncomplete.isEmpty() && targets.isEmpty() && staleScrollCount >= 1)

                    if (reachedEnd) {
                        phase1Done = true
                    } else {
                        lastFullText = parsed.fullText
                        val dyPx = computeAdaptiveDownScrollPx(
                            parsed = parsed,
                            pendingIncomplete = pendingIncomplete
                        )
                        val scrolled = performPassthroughScroll(
                            acc = acc,
                            dyPx = dyPx,
                            scrollDownContent = true
                        )
                        if (!scrolled) {
                            updateStatus("滚动手势被系统拦截，偏移重试中...")
                            delay(420)
                            val retried = performPassthroughScroll(
                                acc = acc,
                                dyPx = dyPx,
                                scrollDownContent = true,
                                targetSpeedDpPerSec = 240f
                            )
                            if (!retried) {
                                updateStatus("滚动手势失败，请检查无障碍服务是否正常")
                                setIndicatorColor("#EF4444")
                                phase1Failed = true
                                break
                            }
                        }
                        phase1ScrollCount++
                        delay(700)
                    }
                } catch (e: Exception) {
                    updateStatus("滚屏异常：${e.message?.take(60)}")
                    setIndicatorColor("#EF4444")
                    phase1Failed = true
                    break
                } finally {
                    bitmap.recycle()
                }

                if (phase1Done) break
            }

            if (phase1Failed || !isActive || activeLoopMode != LoopMode.SCROLL_DOWN) {
                stopLoop(resetIndicator = !phase1Failed)
                return@launch
            }

            // ==================== 阶段二：全卷向上回扫（仅检查第一次未作答的题） ====================
            if (config.auditAfterFinish && phase1ScrollCount > 0) {
                setIndicatorColor("#8B5CF6")
                updateStatus("初轮完毕(答 $answeredCount / 跳 $skippedCount)，回扫未答题...")
                delay(500)

                val auditedRetryBlocks = mutableListOf<QuestionBlock>()
                var lastAuditText = lastFullText
                var staleTopCount = 0
                var auditFailed = false

                while (isActive && activeLoopMode == LoopMode.SCROLL_DOWN) {
                    val scrolledUp = performPassthroughScroll(
                        acc = acc,
                        dyPx = realScreenHeight * 0.38f,
                        scrollDownContent = false
                    )
                    if (!scrolledUp) {
                        updateStatus("回扫手势被中断，已结束复查")
                        break
                    }
                    delay(680)

                    val bitmap = captureWithoutOverlay()
                    if (bitmap == null) {
                        updateStatus("回扫截屏失败，已暂停")
                        setIndicatorColor("#EF4444")
                        auditFailed = true
                        break
                    }

                    var reachedTop = false
                    try {
                        val parsed = withContext(Dispatchers.Default) { ocrParser.parse(bitmap) }

                        if (isHighlySimilar(lastAuditText, parsed.fullText)) {
                            staleTopCount++
                        } else {
                            staleTopCount = 0
                        }
                        lastAuditText = parsed.fullText

                        val missedTargets = mutableListOf<QuestionBlock>()
                        for (block in parsed.blocks) {
                            // 严格只检查第一次未作答的题：第一轮已成功作答或原本已做的题直接跳过，不复检、不重复点击
                            if (isBlockAlreadySolved(block, handledBlocks)) continue

                            if (isBlockAnsweredOnScreen(acc, block)) {
                                handledBlocks.add(block)
                                skippedCount++
                                continue
                            }

                            if (isBlockAlreadySolved(block, auditedRetryBlocks)) continue

                            val readyInAudit = block.isLikelyComplete ||
                                (staleTopCount >= 1 && (block.optionPoints.size >= 2 ||
                                    block.detectedTypeHint == "填空题" ||
                                    block.detectedTypeHint == "简答题"))
                            if (!readyInAudit) continue

                            missedTargets.add(block)
                        }

                        if (missedTargets.isNotEmpty()) {
                            val modeTag = if (config.enableVision) "识图" else "文本"
                            val labels = missedTargets.joinToString(",") { it.questionNumber?.let { n -> "第${n}题" } ?: it.id }
                            updateStatus("回扫发现未答题($labels)，补答中($modeTag)...")

                            val answers = llmClient.solveBatch(
                                config,
                                missedTargets,
                                if (config.enableVision) bitmap else null
                            )
                            val batchRes = applyBatchAnswers(acc, missedTargets, answers)
                            auditedRetryBlocks.addAll(missedTargets)
                            val repairedBlocks = missedTargets.filter { it.id.uppercase() in batchRes.succeededIds }
                            for (b in repairedBlocks) {
                                if (!isBlockAlreadySolved(b, handledBlocks)) {
                                    handledBlocks.add(b)
                                }
                            }
                            repairedCount += repairedBlocks.size
                            updateStatus("已补漏 $repairedCount 题 · ${batchRes.summary}")
                            delay(420)
                        } else {
                            updateStatus("回扫未答题中 · 初答 $answeredCount / 跳 $skippedCount / 补漏 $repairedCount")
                        }

                        if (staleTopCount >= 2) {
                            reachedTop = true
                        }
                    } catch (e: Exception) {
                        updateStatus("回扫异常：${e.message?.take(60)}")
                        setIndicatorColor("#EF4444")
                        auditFailed = true
                        break
                    } finally {
                        bitmap.recycle()
                    }

                    if (reachedTop) break
                }

                if (auditFailed) {
                    stopLoop(resetIndicator = false)
                    return@launch
                }

                val finalMsg = if (repairedCount > 0) {
                    "全部完成并复查完毕 · 初答 $answeredCount · 跳已做 $skippedCount · 补漏 $repairedCount 题"
                } else {
                    "全部完成并复查无漏题 · 作答 $answeredCount · 跳过已做 $skippedCount 题"
                }
                updateStatus(finalMsg)
                Toast.makeText(this@FloatingControlService, finalMsg, Toast.LENGTH_LONG).show()
            } else {
                val msg = "已滑到底部 · 作答 $answeredCount · 跳过已做 $skippedCount 题，请人工核对提交"
                updateStatus(msg)
                Toast.makeText(this@FloatingControlService, msg, Toast.LENGTH_LONG).show()
            }

            stopLoop(resetIndicator = true)
        }
    }

    /**
     * 基于当前屏幕题块坐标，动态计算向下滚动的精确像素距离：
     * - 若底部存在截断/未答完的题块，将其顶部对齐至屏幕上方安全区（0.15H），单步上限 0.46H；
     * - 若当前屏所有题块均已处理，将最后一个题块底部推至 0.16H（保留安全重叠区），单步上限 0.44H；
     * 配合无惯性拖动手势，无论短题还是长题都不会跳过任何题目。
     */
    private fun computeAdaptiveDownScrollPx(
        parsed: ParsedScreen,
        pendingIncomplete: List<QuestionBlock>
    ): Float {
        val h = realScreenHeight.toFloat()
        val safeTopAnchor = h * 0.15f

        val firstPending = pendingIncomplete.firstOrNull()
        if (firstPending != null) {
            return if (firstPending.topY <= h * 0.25f) {
                h * 0.28f
            } else {
                (firstPending.topY - safeTopAnchor).coerceIn(h * 0.18f, h * 0.42f)
            }
        }

        val lastBlock = parsed.blocks.lastOrNull()
        if (lastBlock != null) {
            return (lastBlock.bottomY - h * 0.18f).coerceIn(h * 0.20f, h * 0.40f)
        }

        return h * 0.34f
    }

    private fun startPageLoop() {
        stopLoop()
        activeLoopMode = LoopMode.PAGE_NEXT
        stylePillButton(pageBtn, "暂停翻页", "#EA580C")
        setIndicatorColor("#3B82F6")

        runJob = serviceScope.launch {
            val acc = AutoClickAccessibilityService.instance
            if (acc == null) {
                updateStatus("无障碍服务未开启，请先在主界面授权")
                setIndicatorColor("#F59E0B")
                stopLoop(resetIndicator = false)
                return@launch
            }
            val config = configStore.load()
            if (config.apiKey.isBlank()) {
                updateStatus("未配置 API Key，请返回主界面填写")
                setIndicatorColor("#F59E0B")
                stopLoop(resetIndicator = false)
                return@launch
            }

            var lastText = ""
            var sameCount = 0
            while (isActive && activeLoopMode == LoopMode.PAGE_NEXT) {
                val bitmap = captureWithoutOverlay()
                if (bitmap == null) {
                    updateStatus("截屏失败，已暂停")
                    setIndicatorColor("#EF4444")
                    stopLoop(resetIndicator = false)
                    break
                }
                var hasError = false
                val screenText = try {
                    val parsed = withContext(Dispatchers.Default) { ocrParser.parse(bitmap) }
                    val firstBlock = parsed.blocks.firstOrNull()
                    if (config.skipAnswered && firstBlock != null && isBlockAnsweredOnScreen(acc, firstBlock)) {
                        updateStatus("本题已作答，自动跳过并翻页...")
                        advanceToNextPage(acc, parsed)
                    } else {
                        executeSingleQuestionOnBitmap(acc, config, bitmap, parsed, autoNext = true)
                    }
                } catch (e: Exception) {
                    updateStatus("异常：${e.message?.take(60)}")
                    setIndicatorColor("#EF4444")
                    hasError = true
                    null
                } finally {
                    bitmap.recycle()
                }

                if (screenText == null) {
                    stopLoop(resetIndicator = !hasError)
                    break
                }
                if (isHighlySimilar(lastText, screenText)) {
                    sameCount++
                    if (sameCount >= 2) {
                        updateStatus("页面未变化，已自动暂停防卡死")
                        stopLoop()
                        break
                    }
                } else {
                    sameCount = 0
                }
                lastText = screenText
                delay(1100)
            }
        }
    }

    private suspend fun advanceToNextPage(
        acc: AutoClickAccessibilityService,
        parsed: ParsedScreen
    ): String? {
        if (parsed.hasSubmitOnly) {
            val prog = if (parsed.progressCurrent != null && parsed.progressTotal != null) {
                "(${parsed.progressCurrent}/${parsed.progressTotal})"
            } else {
                ""
            }
            updateStatus("已到达最后一题$prog，自动暂停请人工核对提交！")
            return null
        }

        // 优先使用精准 OCR 定位的“下一题”坐标，其次使用无障碍节点树直接定位
        var nextPt = parsed.nextButtonPoint ?: acc.findNextButtonPoint(realScreenWidth, realScreenHeight)

        // 若未找到且当前屏幕上尚未出现导航栏（说明是一道超长题，按钮还在屏幕下方），下滑后再找一次
        if (nextPt == null && !parsed.navBarVisible) {
            performPassthroughScroll(
                acc = acc,
                dyPx = realScreenHeight * 0.38f,
                scrollDownContent = true
            )
            delay(700)
            nextPt = acc.findNextButtonPoint(realScreenWidth, realScreenHeight)
            if (nextPt == null) {
                val retryBmp = captureWithoutOverlay()
                if (retryBmp != null) {
                    val retryParsed = withContext(Dispatchers.Default) { ocrParser.parse(retryBmp) }
                    retryBmp.recycle()
                    if (retryParsed.hasSubmitOnly) {
                        updateStatus("已到达最后一题，自动暂停请人工核对提交！")
                        return null
                    }
                    nextPt = retryParsed.nextButtonPoint
                }
            }
        }

        if (nextPt != null) {
            delay(350)
            performPassthroughTap(acc, nextPt.x, nextPt.y)
            return parsed.fullText
        }

        if (parsed.navBarVisible) {
            updateStatus("导航栏已无「下一题」（可能已到末题），已自动暂停")
        } else {
            updateStatus("未找到「下一题」，已自动暂停")
        }
        return null
    }

    private suspend fun executeSingleQuestionOnBitmap(
        acc: AutoClickAccessibilityService,
        config: ModelConfig,
        bitmap: Bitmap,
        parsed: ParsedScreen,
        autoNext: Boolean
    ): String? {
        val modeTag = if (config.enableVision) "识图" else "文本"
        updateStatus("请求 ${config.modelId} ($modeTag)...")

        val ai = llmClient.solve(config, parsed, if (config.enableVision) bitmap else null)
        copyBtn?.visibility = View.GONE

        if (isTextAnswerType(ai)) {
            val texts = ai.safeTexts
            lastGeneratedTextAnswer = texts.joinToString("\n")
            copyBtn?.visibility = View.VISIBLE
            setOverlayTouchable(false)
            delay(45)
            val count = try {
                acc.fillTextFields(texts, parsed.inputFallbackPoints)
            } finally {
                setOverlayTouchable(true)
            }
            if (count > 0) {
                updateStatus("已自动填入 ${count} 处 · ${ai.safeReason}")
            } else {
                updateStatus("未定位到输入框，请点下方「复制」手动粘贴")
            }
        } else {
            val clicked = mutableListOf<String>()
            val choiceTokens = expandChoiceTokens(ai.safeChoices)
            for (ans in choiceTokens) {
                val pt = resolveChoicePoint(ans, parsed.optionPoints, parsed.optionTexts)
                if (pt != null) {
                    val ok = performPassthroughTap(acc, pt.x, pt.y)
                    if (ok) clicked.add(ans)
                    delay(320)
                }
            }
            if (clicked.isNotEmpty()) {
                updateStatus("已选 ${clicked.joinToString(",")} · ${ai.safeReason}")
            } else {
                updateStatus("未点中（选项坐标未匹配）· ${ai.safeReason}")
            }
        }

        if (autoNext) {
            return advanceToNextPage(acc, parsed)
        }
        return parsed.fullText
    }

    private suspend fun applyBatchAnswers(
        acc: AutoClickAccessibilityService,
        blocks: List<QuestionBlock>,
        answers: List<AiAnswer>
    ): BatchApplyResult {
        val batchIdToIndex = blocks.indices.associateBy { "Q${it + 1}" }
        val qNumToIndex = mutableMapOf<String, Int>()
        blocks.forEachIndexed { idx, b ->
            val qn = b.questionNumber
            if (!qn.isNullOrBlank()) qNumToIndex.putIfAbsent(qn, idx)
        }
        val usedIndices = mutableSetOf<Int>()

        val results = mutableListOf<String>()
        val succeededIds = mutableSetOf<String>()
        val textCollector = mutableListOf<String>()

        for ((index, ai) in answers.withIndex()) {
            val rawId = ai.safeId.uppercase()
            val digitsOnly = rawId.filter { it.isDigit() }
            val resolvedIdx = when {
                batchIdToIndex[rawId] != null && batchIdToIndex[rawId] !in usedIndices -> batchIdToIndex[rawId]!!
                qNumToIndex[digitsOnly] != null && qNumToIndex[digitsOnly] !in usedIndices -> qNumToIndex[digitsOnly]!!
                index in blocks.indices && index !in usedIndices -> index
                else -> blocks.indices.firstOrNull { it !in usedIndices } ?: continue
            }
            usedIndices.add(resolvedIdx)

            val block = blocks[resolvedIdx]
            val qLabel = block.questionNumber?.let { "${it}题" } ?: block.id

            if (isTextAnswerType(ai)) {
                val texts = ai.safeTexts
                val joined = texts.joinToString("\n")
                if (joined.isNotBlank()) {
                    textCollector.add("[$qLabel]\n$joined")
                }
                setOverlayTouchable(false)
                delay(45)
                val count = try {
                    acc.fillTextFieldsInRange(
                        texts,
                        block.inputFallbackPoints,
                        block.topY - 40f,
                        block.bottomY + 260f
                    )
                } finally {
                    setOverlayTouchable(true)
                }
                if (count > 0) {
                    succeededIds.add(block.id.uppercase())
                }
                results.add("$qLabel:填${count}空")
            } else {
                val clicked = mutableListOf<String>()
                val choiceTokens = expandChoiceTokens(ai.safeChoices)
                for (ans in choiceTokens) {
                    val pt = resolveChoicePoint(ans, block.optionPoints, block.optionTexts)
                    if (pt != null) {
                        val ok = performPassthroughTap(acc, pt.x, pt.y)
                        if (ok) clicked.add(ans)
                        delay(300)
                    }
                }
                if (clicked.isNotEmpty()) {
                    succeededIds.add(block.id.uppercase())
                    results.add("$qLabel:${clicked.joinToString("")}")
                } else {
                    results.add("$qLabel:未点中")
                }
            }
            delay(200)
        }

        if (textCollector.isNotEmpty()) {
            lastGeneratedTextAnswer = textCollector.joinToString("\n\n")
            copyBtn?.visibility = View.VISIBLE
        }
        return BatchApplyResult(results.joinToString(" "), succeededIds)
    }

    private fun isTextAnswerType(ai: AiAnswer): Boolean {
        val t = ai.safeType
        if (t in setOf("fill_blank", "short_answer", "fill", "blank", "essay", "subjective", "填空", "简答", "填空题", "简答题", "论述题", "计算题")) {
            return true
        }
        if (t in setOf("single", "multiple", "judge", "single_choice", "multiple_choice", "choice", "judgment", "true_false", "单选", "多选", "判断", "单选题", "多选题", "判断题")) {
            return false
        }
        return ai.safeChoices.isEmpty() && ai.safeTexts.isNotEmpty()
    }

    private fun expandChoiceTokens(rawList: List<String>): List<String> {
        val out = linkedSetOf<String>()
        val judgeSet = setOf("正确", "错误", "对", "错", "TRUE", "FALSE", "T", "F", "√", "×")
        val pureMultiLetters = Regex("^[A-H](?:[,，、;；/\\s]*[A-H])+$")
        val leadingLetter = Regex("^(?:选项|答案)?[(（\\[【]?\\s*([A-H])(?:[.、,，:：)）\\]】\\s]+|$)")

        for (raw in rawList) {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) continue
            val upper = cleaned.uppercase()

            if (upper in judgeSet) {
                out.add(upper)
                continue
            }
            if (pureMultiLetters.matches(upper)) {
                for (ch in upper) {
                    if (ch in 'A'..'H') out.add(ch.toString())
                }
                continue
            }
            val leadMatch = leadingLetter.find(upper)
            if (leadMatch != null) {
                out.add(leadMatch.groupValues[1])
                continue
            }
            out.add(cleaned)
        }
        return out.toList()
    }

    private suspend fun captureWithoutOverlay(): Bitmap? {
        if (!capturer.isActive) return null
        floatingContainer?.visibility = View.INVISIBLE
        floatingContainer?.invalidate()
        capturer.beginCaptureWindow()
        delay(200)
        var bitmap = capturer.endCaptureWindow()

        if (bitmap == null && capturer.isActive) {
            capturer.beginCaptureWindow()
            floatingContainer?.alpha = 0.01f
            floatingContainer?.visibility = View.VISIBLE
            delay(50)
            floatingContainer?.visibility = View.INVISIBLE
            delay(180)
            bitmap = capturer.endCaptureWindow()
            floatingContainer?.alpha = 1f
        }

        floatingContainer?.visibility = View.VISIBLE
        return bitmap
    }

    /**
     * 严格判定两道题是否为同一题（彻底避免不同题号、相似题干被误判为同一题而跳过）：
     * 1) 若两题均识别出题号且题号不同 -> 绝对不是同一题；
     * 2) 若题号相同且题型相同 -> 按顺序编辑距离核验题干（>=0.78）与选项 A（>=0.75）；
     * 3) 若某题因题号滑出顶部而无题号 -> 严格要求题干长度 >=10、顺序编辑距离 >=0.90 且选项 A 匹配（>=0.80）。
     */
    private fun isBlockAlreadySolved(block: QuestionBlock, solved: List<QuestionBlock>): Boolean {
        for (prev in solved) {
            val numA = block.questionNumber
            val numB = prev.questionNumber

            if (numA != null && numB != null) {
                if (numA != numB) continue
                if (block.detectedTypeHint != prev.detectedTypeHint) continue

                val stemOk = block.stemSignature.isBlank() || prev.stemSignature.isBlank() ||
                    levenshteinSimilarity(block.stemSignature, prev.stemSignature) >= 0.78f
                val optAOk = block.optionASignature.length < 4 || prev.optionASignature.length < 4 ||
                    levenshteinSimilarity(block.optionASignature, prev.optionASignature) >= 0.75f
                if (stemOk && optAOk) return true
                continue
            }

            if (block.stemSignature.length >= 10 && prev.stemSignature.length >= 10) {
                val stemSim = levenshteinSimilarity(block.stemSignature, prev.stemSignature)
                if (stemSim >= 0.90f) {
                    val optAOk = block.optionASignature.length < 4 || prev.optionASignature.length < 4 ||
                        levenshteinSimilarity(block.optionASignature, prev.optionASignature) >= 0.80f
                    if (optAOk) return true
                }
            }
        }
        return false
    }

    private fun levenshteinSimilarity(a: String, b: String): Float {
        if (a == b) return 1f
        if (a.isEmpty() || b.isEmpty()) return 0f
        val n = a.length
        val m = b.length
        var prev = IntArray(m + 1) { it }
        var curr = IntArray(m + 1)
        for (i in 1..n) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..m) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    prev[j] + 1,
                    curr[j - 1] + 1,
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return 1f - (prev[m].toFloat() / maxOf(n, m).toFloat())
    }

    private fun resolveChoicePoint(
        ans: String,
        map: Map<String, PointF>,
        optionTexts: Map<String, String> = emptyMap()
    ): PointF? {
        val clean = ans.trim().uppercase()
        map[clean]?.let { return it }
        when (clean) {
            "正确", "对", "TRUE", "T", "√" -> return map["正确"] ?: map["对"] ?: map["A"]
            "错误", "错", "FALSE", "F", "×" -> return map["错误"] ?: map["错"] ?: map["B"]
        }
        val normAns = ans.replace(Regex("[\\s\\p{Punct}，。？！；：（）【】《》、]"), "")
        if (normAns.length >= 2 && optionTexts.isNotEmpty()) {
            var bestKey: String? = null
            var bestScore = 0f
            for ((k, body) in optionTexts) {
                val normBody = body.replace(Regex("[\\s\\p{Punct}，。？！；：（）【】《》、]"), "")
                if (normBody.isEmpty()) continue
                if (normBody == normAns || normBody.contains(normAns) || normAns.contains(normBody)) {
                    map[k]?.let { return it }
                }
                val sim = levenshteinSimilarity(normAns, normBody)
                if (sim > bestScore) {
                    bestScore = sim
                    bestKey = k
                }
            }
            if (bestKey != null && bestScore >= 0.72f) {
                return map[bestKey]
            }
        }
        return null
    }

    private fun isHighlySimilar(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val setA = a.toSet()
        val setB = b.toSet()
        val overlap = setA.intersect(setB).size.toFloat()
        return (overlap / maxOf(setA.size, setB.size)) > 0.92f
    }

    private fun updateStatus(msg: String) {
        statusTextView?.text = msg
    }

    override fun onDestroy() {
        isRunning = false
        stopLoop()
        serviceScope.cancel()
        capturer.release()
        floatingContainer?.let { runCatching { windowManager.removeView(it) } }
        floatingContainer = null
        super.onDestroy()
    }
}
