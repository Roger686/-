package com.example.autoquiz

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FactCheck
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RemoveRedEye
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.ShortText
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.autoquiz.core.LlmClient
import com.example.autoquiz.data.ConfigStore
import com.example.autoquiz.service.AutoClickAccessibilityService
import com.example.autoquiz.service.FloatingControlService
import kotlinx.coroutines.launch

private val BrandBlue = Color(0xFF2563EB)
private val BrandIndigo = Color(0xFF4F46E5)
private val SurfaceBg = Color(0xFFF4F6FA)
private val CardWhite = Color(0xFFFFFFFF)
private val CardBorder = Color(0xFFE5EAF3)
private val TextPrimary = Color(0xFF0F172A)
private val TextSecondary = Color(0xFF64748B)
private val SuccessGreen = Color(0xFF10B981)
private val SuccessBg = Color(0xFFECFDF5)
private val WarnBg = Color(0xFFFFFBEB)
private val ErrorRed = Color(0xFFDC2626)
private val ErrorBg = Color(0xFFFEF2F2)

private data class ApiPreset(
    val name: String,
    val baseUrl: String,
    val modelId: String,
    val vision: Boolean
)

private val PRESETS = listOf(
    ApiPreset("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat", false),
    ApiPreset("通义视觉", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-vl-max", true),
    ApiPreset("硅基流动", "https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3", false),
    ApiPreset("智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4v-flash", true)
)

private val SHORT_ANSWER_PRESETS = listOf(
    "极简 50字内" to "极简回答：仅输出最核心的一两句结论或关键词，不要任何展开解释和Markdown符号，严格控制在50字以内。",
    "标准 80字内" to "精简回答：直击核心得分点，去掉铺垫和废话，纯文本输出（禁止使用**、#等Markdown符号），控制在80字以内。",
    "分点 120字内" to "精简分点回答：用 1. 2. 3. 直接列出核心要点，每点不超过20字，不要铺垫和Markdown符号，总计120字以内。"
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }
        setContent {
            val colorScheme = lightColorScheme(
                primary = BrandBlue,
                onPrimary = Color.White,
                background = SurfaceBg,
                surface = CardWhite,
                onSurface = TextPrimary,
                outline = Color(0xFFCBD5E1)
            )
            MaterialTheme(colorScheme = colorScheme) {
                ConfigScreen()
            }
        }
    }
}

@Composable
fun ConfigScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val store = remember { ConfigStore(context) }
    val llmClient = remember { LlmClient() }
    val scope = rememberCoroutineScope()

    var config by remember { mutableStateOf(store.load()) }
    var showApiKey by remember { mutableStateOf(false) }
    var isTesting by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    var hasOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasAcc by remember { mutableStateOf(AutoClickAccessibilityService.instance != null) }
    var isPanelRunning by remember { mutableStateOf(FloatingControlService.isRunning) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlay = Settings.canDrawOverlays(context)
                hasAcc = AutoClickAccessibilityService.instance != null
                isPanelRunning = FloatingControlService.isRunning
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val screenCaptureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            store.save(config)
            val svcIntent = Intent(context, FloatingControlService::class.java).apply {
                putExtra(FloatingControlService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(FloatingControlService.EXTRA_RESULT_DATA, result.data)
            }
            context.startForegroundService(svcIntent)
            isPanelRunning = true
            statusBanner = true to "悬浮面板已启动，切换到题目页面即可开始"
        } else {
            statusBanner = false to "已取消录屏授权"
        }
    }

    Scaffold(
        containerColor = SurfaceBg,
        bottomBar = {
            Surface(
                color = CardWhite,
                shadowElevation = 10.dp,
                border = BorderStroke(1.dp, CardBorder)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 14.dp)
                ) {
                    Button(
                        onClick = {
                            if (!Settings.canDrawOverlays(context)) {
                                statusBanner = false to "请先开启「悬浮窗权限」"
                                return@Button
                            }
                            if (AutoClickAccessibilityService.instance == null) {
                                statusBanner = false to "提示：无障碍未开启，点击选项将无法自动执行"
                            }
                            store.save(config)
                            val mpm = context.getSystemService(MediaProjectionManager::class.java)
                            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(15.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = BrandBlue)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (isPanelRunning) "重新授权并刷新悬浮窗" else "启动悬浮答题面板",
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Brush.linearGradient(listOf(BrandBlue, BrandIndigo))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "AI 答题助手",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            color = Color(0xFFDBEAFE),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "v1.9",
                                color = BrandBlue,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "精准无惯性滚屏 · 自动跳过已做 · 全卷回扫查漏",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                }
            }

            SectionCard(title = "系统权限准备", subtitle = "首次使用需开启以下两项授权") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    PermissionTile(
                        title = "悬浮窗权限",
                        granted = hasOverlay,
                        icon = Icons.Rounded.Layers,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                            context.startActivity(intent)
                        }
                    )
                    PermissionTile(
                        title = "无障碍服务",
                        granted = hasAcc,
                        icon = Icons.Rounded.AccessibilityNew,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    )
                }

                if (!hasAcc) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        color = WarnBg,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFFDE68A)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "安卓 13–15 若无障碍开关呈灰色：长按桌面图标 → 应用信息 → 右上角菜单 → 允许受限设置，再回来开启即可。",
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                            color = Color(0xFF92400E),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }
            }

            SectionCard(title = "大模型 API 配置", subtitle = "兼容标准 OpenAI 接口协议，支持一键切换预设") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (preset in PRESETS) {
                        val selected = config.baseUrl.trimEnd('/') == preset.baseUrl.trimEnd('/') &&
                            config.modelId.trim() == preset.modelId
                        FilterChip(
                            selected = selected,
                            onClick = {
                                config = config.copy(
                                    baseUrl = preset.baseUrl,
                                    modelId = preset.modelId,
                                    enableVision = preset.vision
                                )
                            },
                            label = {
                                Text(
                                    text = preset.name,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            },
                            shape = RoundedCornerShape(10.dp)
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                OutlinedTextField(
                    value = config.baseUrl,
                    onValueChange = { config = config.copy(baseUrl = it) },
                    label = { Text("Base URL") },
                    placeholder = { Text("https://api.deepseek.com/v1") },
                    singleLine = true,
                    shape = RoundedCornerShape(13.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(10.dp))

                OutlinedTextField(
                    value = config.modelId,
                    onValueChange = { config = config.copy(modelId = it) },
                    label = { Text("Model ID") },
                    placeholder = { Text("如 deepseek-chat / qwen-vl-max") },
                    singleLine = true,
                    shape = RoundedCornerShape(13.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(10.dp))

                OutlinedTextField(
                    value = config.apiKey,
                    onValueChange = { config = config.copy(apiKey = it) },
                    label = { Text("API Key") },
                    placeholder = { Text("sk-...") },
                    singleLine = true,
                    shape = RoundedCornerShape(13.dp),
                    visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showApiKey = !showApiKey }) {
                            Icon(
                                imageVector = if (showApiKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = "显示或隐藏密钥",
                                tint = TextSecondary
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(12.dp))

                ToggleSettingRow(
                    icon = Icons.Rounded.RemoveRedEye,
                    title = "多模态识图模式",
                    subtitle = "含公式、电路图或图片选项时开启（需选视觉模型）",
                    checked = config.enableVision,
                    onCheckedChange = {
                        config = config.copy(enableVision = it)
                        store.save(config)
                    }
                )

                Spacer(Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            store.save(config)
                            statusBanner = true to "配置已保存到本地"
                        },
                        modifier = Modifier.weight(1f).height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("保存配置", fontSize = 13.5.sp)
                    }

                    OutlinedButton(
                        enabled = !isTesting,
                        onClick = {
                            if (config.apiKey.isBlank()) {
                                statusBanner = false to "请先输入 API Key 再测试"
                                return@OutlinedButton
                            }
                            store.save(config)
                            isTesting = true
                            statusBanner = null
                            scope.launch {
                                val res = runCatching { llmClient.testConnection(config) }
                                isTesting = false
                                statusBanner = res.fold(
                                    onSuccess = { true to it },
                                    onFailure = { false to "测试失败：${it.message}" }
                                )
                            }
                        },
                        modifier = Modifier.weight(1f).height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (isTesting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("测试中...", fontSize = 13.5.sp)
                        } else {
                            Icon(Icons.Rounded.Speed, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("连通性测试", fontSize = 13.5.sp)
                        }
                    }
                }

                if (statusBanner != null) {
                    val (ok, msg) = statusBanner!!
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        color = if (ok) SuccessBg else ErrorBg,
                        shape = RoundedCornerShape(11.dp),
                        border = BorderStroke(1.dp, if (ok) Color(0xFFA7F3D0) else Color(0xFFFECACA)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = if (ok) SuccessGreen else ErrorRed,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = msg,
                                fontSize = 12.sp,
                                color = if (ok) Color(0xFF065F46) else Color(0xFF991B1B)
                            )
                        }
                    }
                }
            }

            SectionCard(title = "智能答题策略", subtitle = "默认开启，实时生效，专为章节测验长短题混排优化") {
                ToggleSettingRow(
                    icon = Icons.Rounded.FastForward,
                    title = "自动跳过已做题目",
                    subtitle = "检测实心高亮选项或已填输入框，自动跳过不重复点击",
                    checked = config.skipAnswered,
                    onCheckedChange = {
                        config = config.copy(skipAnswered = it)
                        store.save(config)
                    }
                )
                Spacer(Modifier.height(10.dp))
                ToggleSettingRow(
                    icon = Icons.Rounded.FactCheck,
                    title = "完成后自动回扫查漏",
                    subtitle = "滚屏到底后自动向上回扫，仅补答第一轮未作答的题，不重复点击已做题",
                    checked = config.auditAfterFinish,
                    onCheckedChange = {
                        config = config.copy(auditAfterFinish = it)
                        store.save(config)
                    }
                )
                Spacer(Modifier.height(10.dp))
                ToggleSettingRow(
                    icon = Icons.Rounded.ShortText,
                    title = "简答题精简前置条件",
                    subtitle = "搜索简答/论述/名词解释等主观题时自动附加精简约束，并自动去除Markdown符号",
                    checked = config.conciseShortAnswer,
                    onCheckedChange = {
                        config = config.copy(conciseShortAnswer = it)
                        store.save(config)
                    }
                )
                if (config.conciseShortAnswer) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for ((label, promptText) in SHORT_ANSWER_PRESETS) {
                            val selected = config.shortAnswerPrefix.trim() == promptText
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    config = config.copy(shortAnswerPrefix = promptText)
                                    store.save(config)
                                },
                                label = {
                                    Text(
                                        text = label,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                },
                                shape = RoundedCornerShape(10.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = config.shortAnswerPrefix,
                        onValueChange = {
                            config = config.copy(shortAnswerPrefix = it)
                            store.save(config)
                        },
                        label = { Text("简答题前置条件（可自定义）") },
                        minLines = 2,
                        maxLines = 4,
                        shape = RoundedCornerShape(13.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            SectionCard(title = "悬浮窗模式说明", subtitle = "录屏弹窗请选择「共享整个屏幕」") {
                ModeHintRow("单步答题", "仅答当前屏幕内的完整未做题，适合人工把控节奏", BrandBlue)
                Spacer(Modifier.height(8.dp))
                ModeHintRow("滚屏连答", "自适应无惯性精准拖动，按题块长度动态滚屏，到底后自动向上回扫查漏", SuccessGreen)
                Spacer(Modifier.height(8.dp))
                ModeHintRow("翻页连答", "适合单题一页带「下一题」按钮的界面，到交卷页自动暂停", Color(0xFF7C3AED))
            }

            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun ToggleSettingRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Surface(
        color = if (checked) Color(0xFFEFF6FF) else Color(0xFFF8FAFC),
        shape = RoundedCornerShape(13.dp),
        border = BorderStroke(
            1.dp,
            if (checked) Color(0xFFBFDBFE) else CardBorder
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (checked) BrandBlue else TextSecondary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary
                )
                Text(
                    text = subtitle,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = TextSecondary
                )
            }
            Spacer(Modifier.width(6.dp))
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange
            )
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        color = CardWhite,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, CardBorder),
        shadowElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = TextSecondary,
                modifier = Modifier.padding(top = 2.dp, bottom = 12.dp)
            )
            content()
        }
    }
}

@Composable
private fun PermissionTile(
    title: String,
    granted: Boolean,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        color = if (granted) SuccessBg else Color(0xFFF8FAFC),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, if (granted) Color(0xFFA7F3D0) else CardBorder),
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(if (granted) Color(0xFFD1FAE5) else Color(0xFFE2E8F0)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (granted) SuccessGreen else TextSecondary,
                        modifier = Modifier.size(17.dp)
                    )
                }
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (granted) "已开启" else "去开启",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (granted) SuccessGreen else BrandBlue
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary
            )
        }
    }
}

@Composable
private fun ModeHintRow(tag: String, desc: String, color: Color) {
    Row(verticalAlignment = Alignment.Top) {
        Surface(
            color = color.copy(alpha = 0.12f),
            shape = RoundedCornerShape(6.dp)
        ) {
            Text(
                text = tag,
                color = color,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = desc,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = TextSecondary,
            modifier = Modifier.weight(1f)
        )
    }
}
