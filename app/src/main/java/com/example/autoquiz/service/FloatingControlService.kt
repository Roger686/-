package com.example.autoquiz.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.example.autoquiz.core.LlmClient
import com.example.autoquiz.core.OcrLayoutParser
import com.example.autoquiz.core.ScreenCapturer
import com.example.autoquiz.data.ConfigStore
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
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var windowManager: WindowManager
    private lateinit var configStore: ConfigStore
    private val capturer = ScreenCapturer()
    private val ocrParser = OcrLayoutParser()
    private val llmClient = LlmClient()

    private var floatingRoot: LinearLayout? = null
    private var statusTextView: TextView? = null
    private var autoBtn: Button? = null
    private var copyBtn: Button? = null
    private var lastGeneratedTextAnswer: String = ""

    private var runJob: Job? = null
    private var isAutoLooping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        configStore = ConfigStore(this)
        startAsForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != -1 && resultData != null) {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, resultData)
            if (projection != null) {
                val metrics = resources.displayMetrics
                capturer.start(projection, metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
                if (floatingRoot == null) {
                    setupFloatingWindow()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "AI 答题悬浮窗服务", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(channel)

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AI 答题助手运行中")
            .setContentText("屏幕捕获与悬浮控制条已就绪")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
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
            x = 24
            y = 260
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 18, 24, 18)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E61C2430"))
                cornerRadius = 28f
            }
        }

        val titleBar = TextView(this).apply {
            text = "≡ AI 答题面板（按住拖动）"
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 12f
        }

        val statusTv = TextView(this).apply {
            text = "就绪：切到题目页点击答题"
            setTextColor(Color.WHITE)
            textSize = 12f
            maxWidth = 620
            setPadding(0, 8, 0, 12)
        }
        statusTextView = statusTv

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val stepBtn = createChipButton("单步答题", "#2563EB") {
            if (isAutoLooping) stopLoop()
            runSingleStep()
        }

        val loopBtn = createChipButton("自动连答", "#059669") {
            if (isAutoLooping) stopLoop() else startAutoLoop()
        }
        autoBtn = loopBtn

        val closeBtn = createChipButton("关闭", "#DC2626") {
            stopSelf()
        }

        val copyAnswerBtn = createChipButton("复制简答", "#475569") {
            if (lastGeneratedTextAnswer.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ai_answer", lastGeneratedTextAnswer))
                Toast.makeText(this, "已复制答案到剪贴板", Toast.LENGTH_SHORT).show()
            }
        }.apply { visibility = View.GONE }
        copyBtn = copyAnswerBtn

        btnRow.addView(stepBtn)
        btnRow.addView(loopBtn)
        btnRow.addView(copyAnswerBtn)
        btnRow.addView(closeBtn)

        root.addView(titleBar)
        root.addView(statusTv)
        root.addView(btnRow)

        var initX = 0
        var initY = 0
        var downX = 0f
        var downY = 0f
        titleBar.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x; initY = params.y
                    downX = event.rawX; downY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX - downX) > 4 || abs(event.rawY - downY) > 4) {
                        params.x = initX + (event.rawX - downX).toInt()
                        params.y = initY + (event.rawY - downY).toInt()
                        windowManager.updateViewLayout(root, params)
                    }
                    true
                }
                else -> false
            }
        }

        floatingRoot = root
        windowManager.addView(root, params)
    }

    private fun createChipButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            setTextColor(Color.WHITE)
            isAllCaps = false
            setPadding(18, 8, 18, 8)
            minWidth = 0
            minHeight = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 16f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 10, 0) }
            setOnClickListener { onClick() }
        }
    }

    private fun runSingleStep() {
        runJob?.cancel()
        runJob = serviceScope.launch {
            executeOneQuestion(autoNext = false)
        }
    }

    private fun startAutoLoop() {
        isAutoLooping = true
        autoBtn?.text = "暂停"
        runJob?.cancel()
        runJob = serviceScope.launch {
            var lastText = ""
            var sameCount = 0
            while (isActive && isAutoLooping) {
                val screenText = executeOneQuestion(autoNext = true)
                if (screenText == null) {
                    stopLoop()
                    break
                }
                if (isHighlySimilar(lastText, screenText)) {
                    sameCount++
                    if (sameCount >= 2) {
                        updateStatus("检测到页面未变化，已自动暂停防卡死")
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

    private fun stopLoop() {
        isAutoLooping = false
        runJob?.cancel()
        autoBtn?.text = "自动连答"
    }

    private suspend fun executeOneQuestion(autoNext: Boolean): String? {
        val acc = AutoClickAccessibilityService.instance
        if (acc == null) {
            updateStatus("错误：无障碍服务未开启")
            return null
        }
        val config = configStore.load()
        if (config.apiKey.isBlank()) {
            updateStatus("错误：请先在主界面填写 API Key")
            return null
        }

        updateStatus("正在截屏识别...")
        floatingRoot?.visibility = View.INVISIBLE
        delay(130)
        val bitmap = withContext(Dispatchers.IO) { capturer.captureFrame() }
        floatingRoot?.visibility = View.VISIBLE

        if (bitmap == null) {
            updateStatus("截屏失败，请重试")
            return null
        }

        return try {
            val parsed = withContext(Dispatchers.Default) { ocrParser.parse(bitmap) }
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
                            acc.performTap(pt.x, pt.y)
                            clicked.add(ans)
                            delay(350)
                        }
                    }
                    updateStatus("已选 ${clicked.joinToString(",")} | ${ai.brief_reason}")
                }
                "fill_blank", "short_answer" -> {
                    lastGeneratedTextAnswer = ai.text_answers.joinToString("\n")
                    copyBtn?.visibility = View.VISIBLE
                    val count = acc.fillTextFields(ai.text_answers, parsed.inputFallbackPoints)
                    if (count > 0) {
                        updateStatus("已自动填入 ${count} 处答案 | ${ai.brief_reason}")
                    } else {
                        updateStatus("未定位到输入框，请点「复制简答」手动粘贴")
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
                    val metrics = resources.displayMetrics
                    acc.performSwipeUp(metrics.widthPixels, metrics.heightPixels)
                    delay(600)
                    floatingRoot?.visibility = View.INVISIBLE
                    delay(120)
                    val retryBmp = withContext(Dispatchers.IO) { capturer.captureFrame() }
                    floatingRoot?.visibility = View.VISIBLE
                    if (retryBmp != null) {
                        nextPt = withContext(Dispatchers.Default) { ocrParser.parse(retryBmp) }.nextButtonPoint
                        retryBmp.recycle()
                    }
                }
                if (nextPt != null) {
                    delay(400)
                    acc.performTap(nextPt.x, nextPt.y)
                } else {
                    updateStatus("未找到「下一题」，已自动暂停")
                    return null
                }
            }
            parsed.fullText
        } catch (e: Exception) {
            updateStatus("异常：${e.message?.take(60)}")
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun resolveChoicePoint(ans: String, map: Map<String, PointF>): PointF? {
        val clean = ans.trim().uppercase()
        map[clean]?.let { return it }
        return when (clean) {
            "正确", "对", "TRUE", "T" -> map["正确"] ?: map["对"] ?: map["A"]
            "错误", "错", "FALSE", "F" -> map["错误"] ?: map["错"] ?: map["B"]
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
        stopLoop()
        serviceScope.cancel()
        capturer.release()
        floatingRoot?.let { windowManager.removeView(it) }
        floatingRoot = null
        super.onDestroy()
    }
}
