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

        // ========== 1. 展开态：毛玻璃深色卡片 ==========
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
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1AFFFFFF"))
                cornerRadius = dpf(10f)
            }
            layoutParams = LinearLayout.LayoutParams(dp(236), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            }
        }
        statusTextView = statusTv

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dp(236), LinearLayout.LayoutParams.WRAP_CONTENT)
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
            layoutParams = LinearLayout.LayoutParams(dp(236), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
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

    private fun stopLoop(resetIndicator: Boolean = true) {
        activeLoopMode = LoopMode.NONE
        runJob?.cancel()
        stylePillButton(scrollBtn, "滚屏连答", "#059669")
        stylePillButton(pageBtn, "翻页连答", "#7C3AED")
        if (resetIndicator) {
            setIndicatorColor("#10B981")
        }
    }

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
                val multiComplete = parsed.blocks.filter { it.isLikelyComplete }

                if (parsed.blocks.size > 1 && multiComplete.isNotEmpty()) {
                    val modeTag = if (config.enableVision) "识图" else "文本"
                    updateStatus("单步识别 ${multiComplete.size} 题，请求 ${config.modelId} ($modeTag)...")
                    val answers = llmClient.solveBatch(config, multiComplete, if (config.enableVision) bitmap else null)
                    val summary = applyBatchAnswers(acc, multiComplete, answers)
                    setIndicatorColor("#10B981")
                    updateStatus("单步完成 · $summary")
                } else {
                    executeSingleQuestionOnBitmap(acc, config, bitmap, parsed, autoNext = false)
                    setIndicatorColor("#10B981")
                }
            } catch (e: Exception) {
                setIndicatorColor("#EF4444")
                updateStatus("异常：${e.message?.take(60)}")
            } finally {
                bitmap.recycle()
            }
        }
    }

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

            val solvedBlocks = mutableListOf<QuestionBlock>()
            var lastFullText = ""
            var staleScrollCount = 0

            while (isActive && activeLoopMode == LoopMode.SCROLL_DOWN) {
                updateStatus("滚屏扫描当前题目...")
                val bitmap = captureWithoutOverlay()
                if (bitmap == null) {
                    updateStatus("截屏失败，已暂停滚屏")
                    setIndicatorColor("#EF4444")
                    stopLoop(resetIndicator = false)
                    break
                }

                var shouldStop = false
                var hasError = false
                try {
                    val parsed = withContext(Dispatchers.Default) { ocrParser.parse(bitmap) }

                    if (isHighlySimilar(lastFullText, parsed.fullText)) {
                        staleScrollCount++
                    } else {
                        staleScrollCount = 0
                    }

                    val atBottom = parsed.hasBottomAnchor || staleScrollCount >= 1

                    var targets = parsed.blocks.filter { block ->
                        block.isLikelyComplete && !isBlockAlreadySolved(block, solvedBlocks)
                    }

                    if (targets.isEmpty() && atBottom) {
                        targets = parsed.blocks.filter { block ->
                            !isBlockAlreadySolved(block, solvedBlocks) &&
                                (block.optionPoints.size >= 2 ||
                                    block.detectedTypeHint == "填空题" ||
                                    block.detectedTypeHint == "简答题")
                        }
                    }

                    if (targets.isEmpty() && parsed.blocks.size == 1) {
                        val only = parsed.blocks.first()
                        if (!isBlockAlreadySolved(only, solvedBlocks) &&
                            (only.optionPoints.size >= 2 ||
                                only.detectedTypeHint == "填空题" ||
                                only.detectedTypeHint == "简答题")
                        ) {
                            targets = listOf(only)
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
                        val summary = applyBatchAnswers(acc, targets, answers)
                        solvedBlocks.addAll(targets)
                        updateStatus("累计 ${solvedBlocks.size} 题 · $summary")
                        delay(450)
                    } else if (staleScrollCount >= 2) {
                        updateStatus("已滑到底部（共答 ${solvedBlocks.size} 题），请人工核对提交")
                        shouldStop = true
                    } else {
                        updateStatus("本屏已答或未完整露出，继续下滑...")
                    }

                    if (!shouldStop) {
                        if (parsed.hasBottomAnchor && staleScrollCount >= 1 && targets.isEmpty()) {
                            updateStatus("已达测验底部（共答 ${solvedBlocks.size} 题），已暂停")
                            shouldStop = true
                        } else {
                            lastFullText = parsed.fullText
                            acc.performSwipeUp(
                                realScreenWidth,
                                realScreenHeight,
                                startRatio = 0.74f,
                                endRatio = 0.28f,
                                durationMs = 460L
                            )
                            delay(900)
                        }
                    }
                } catch (e: Exception) {
                    updateStatus("滚屏异常：${e.message?.take(60)}")
                    setIndicatorColor("#EF4444")
                    hasError = true
                    shouldStop = true
                } finally {
                    bitmap.recycle()
                }

                if (shouldStop) {
                    stopLoop(resetIndicator = !hasError)
                    break
                }
            }
        }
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
                    executeSingleQuestionOnBitmap(acc, config, bitmap, parsed, autoNext = true)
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
                delay(1200)
            }
        }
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

        when (ai.question_type) {
            "single", "multiple", "judge" -> {
                val clicked = mutableListOf<String>()
                for (ans in ai.choice_answers) {
                    val pt = resolveChoicePoint(ans, parsed.optionPoints)
                    if (pt != null) {
                        acc.performTap(pt.x, pt.y, realScreenWidth.toFloat(), realScreenHeight.toFloat())
                        clicked.add(ans)
                        delay(350)
                    }
                }
                updateStatus("已选 ${clicked.joinToString(",")} · ${ai.brief_reason}")
            }
            "fill_blank", "short_answer" -> {
                lastGeneratedTextAnswer = ai.text_answers.joinToString("\n")
                copyBtn?.visibility = View.VISIBLE
                val count = acc.fillTextFields(ai.text_answers, parsed.inputFallbackPoints)
                if (count > 0) {
                    updateStatus("已自动填入 ${count} 处 · ${ai.brief_reason}")
                } else {
                    updateStatus("未定位到输入框，请点下方「复制」手动粘贴")
                }
            }
        }

        if (autoNext) {
            if (parsed.hasSubmitOnly) {
                updateStatus("已到达交卷页，自动暂停请人工核对！")
                return null
            }
            var nextPt = parsed.nextButtonPoint
            if (nextPt == null) {
                acc.performSwipeUp(realScreenWidth, realScreenHeight)
                delay(600)
                val retryBmp = captureWithoutOverlay()
                if (retryBmp != null) {
                    nextPt = withContext(Dispatchers.Default) { ocrParser.parse(retryBmp) }.nextButtonPoint
                    retryBmp.recycle()
                }
            }
            if (nextPt != null) {
                delay(400)
                acc.performTap(nextPt.x, nextPt.y, realScreenWidth.toFloat(), realScreenHeight.toFloat())
            } else {
                updateStatus("未找到「下一题」，已自动暂停")
                return null
            }
        }
        return parsed.fullText
    }

    private suspend fun applyBatchAnswers(
        acc: AutoClickAccessibilityService,
        blocks: List<QuestionBlock>,
        answers: List<AiAnswer>
    ): String {
        val blockById = blocks.associateBy { it.id.uppercase() }
        val results = mutableListOf<String>()
        val textCollector = mutableListOf<String>()

        for ((index, ai) in answers.withIndex()) {
            val block = blockById[ai.id.uppercase()] ?: blocks.getOrNull(index) ?: continue
            val qLabel = block.questionNumber?.let { "${it}题" } ?: block.id

            when (ai.question_type) {
                "single", "multiple", "judge" -> {
                    val clicked = mutableListOf<String>()
                    for (ans in ai.choice_answers) {
                        val pt = resolveChoicePoint(ans, block.optionPoints)
                        if (pt != null) {
                            acc.performTap(pt.x, pt.y, realScreenWidth.toFloat(), realScreenHeight.toFloat())
                            clicked.add(ans)
                            delay(320)
                        }
                    }
                    results.add("$qLabel:${clicked.joinToString("")}")
                }
                "fill_blank", "short_answer" -> {
                    val joined = ai.text_answers.joinToString("\n")
                    if (joined.isNotBlank()) {
                        textCollector.add("[$qLabel]\n$joined")
                    }
                    val count = acc.fillTextFieldsInRange(
                        ai.text_answers,
                        block.inputFallbackPoints,
                        block.topY - 40f,
                        block.bottomY + 260f
                    )
                    results.add("$qLabel:填${count}空")
                }
            }
            delay(220)
        }

        if (textCollector.isNotEmpty()) {
            lastGeneratedTextAnswer = textCollector.joinToString("\n\n")
            copyBtn?.visibility = View.VISIBLE
        }
        return results.joinToString(" ")
    }

    private suspend fun captureWithoutOverlay(): Bitmap? {
        if (!capturer.isActive) return null
        capturer.beginCaptureWindow()
        floatingContainer?.visibility = View.INVISIBLE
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

    private fun isBlockAlreadySolved(block: QuestionBlock, solved: List<QuestionBlock>): Boolean {
        for (prev in solved) {
            if (block.questionNumber != null && prev.questionNumber == block.questionNumber &&
                block.detectedTypeHint == prev.detectedTypeHint
            ) {
                if (block.stemSignature.isBlank() || prev.stemSignature.isBlank()) return true
                if (isSimilarStem(block.stemSignature, prev.stemSignature)) return true
            }
            if (block.stemSignature.length >= 8 && prev.stemSignature.length >= 8 &&
                isSimilarStem(block.stemSignature, prev.stemSignature)
            ) {
                return true
            }
        }
        return false
    }

    private fun isSimilarStem(a: String, b: String): Boolean {
        if (a == b) return true
        val setA = a.toSet()
        val setB = b.toSet()
        if (setA.isEmpty() || setB.isEmpty()) return false
        val overlap = setA.intersect(setB).size.toFloat()
        return (overlap / maxOf(setA.size, setB.size)) >= 0.65f
    }

    private fun resolveChoicePoint(ans: String, map: Map<String, PointF>): PointF? {
        val clean = ans.trim().uppercase()
        map[clean]?.let { return it }
        return when (clean) {
            "正确", "对", "TRUE", "T", "√" -> map["正确"] ?: map["对"] ?: map["A"]
            "错误", "错", "FALSE", "F", "×" -> map["错误"] ?: map["错"] ?: map["B"]
            else -> null
        }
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
