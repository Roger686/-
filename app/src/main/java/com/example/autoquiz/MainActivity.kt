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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.autoquiz.core.LlmClient
import com.example.autoquiz.data.ConfigStore
import com.example.autoquiz.service.AutoClickAccessibilityService
import com.example.autoquiz.service.FloatingControlService
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ConfigScreen()
                }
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
    var testResult by remember { mutableStateOf("") }
    var hasOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasAcc by remember { mutableStateOf(AutoClickAccessibilityService.instance != null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlay = Settings.canDrawOverlays(context)
                hasAcc = AutoClickAccessibilityService.instance != null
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
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("AI 自动答题助手", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. 系统权限配置", fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    }) {
                        Text(if (hasOverlay) "悬浮窗 ✓" else "授权悬浮窗")
                    }
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }) {
                        Text(if (hasAcc) "无障碍 ✓" else "开启无障碍")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("2. 大模型 API 配置（OpenAI 兼容协议）", fontWeight = FontWeight.SemiBold)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = {
                        config = config.copy(
                            baseUrl = "https://api.deepseek.com/v1",
                            modelId = "deepseek-chat",
                            enableVision = false
                        )
                    }, label = { Text("DeepSeek") })

                    AssistChip(onClick = {
                        config = config.copy(
                            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                            modelId = "qwen-vl-max",
                            enableVision = true
                        )
                    }, label = { Text("通义视觉") })
                }

                OutlinedTextField(
                    value = config.baseUrl,
                    onValueChange = { config = config.copy(baseUrl = it) },
                    label = { Text("Base URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = config.modelId,
                    onValueChange = { config = config.copy(modelId = it) },
                    label = { Text("Model ID（如 deepseek-chat / qwen-vl-max）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = config.apiKey,
                    onValueChange = { config = config.copy(apiKey = it) },
                    label = { Text("API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = config.enableVision,
                        onCheckedChange = { config = config.copy(enableVision = it) }
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("开启多模态识图（公式/图片题必开，需选支持视觉的模型）", style = MaterialTheme.typography.bodySmall)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = {
                        store.save(config)
                        testResult = "配置已保存"
                    }) { Text("保存配置") }

                    OutlinedButton(onClick = {
                        store.save(config)
                        testResult = "测试中..."
                        scope.launch {
                            testResult = try {
                                llmClient.testConnection(config)
                            } catch (e: Exception) {
                                "测试失败：${e.message}"
                            }
                        }
                    }) { Text("连通性测试") }
                }

                if (testResult.isNotBlank()) {
                    Text(testResult, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        Button(
            onClick = {
                if (!Settings.canDrawOverlays(context)) {
                    testResult = "请先授予悬浮窗权限"
                    return@Button
                }
                store.save(config)
                val mpm = context.getSystemService(MediaProjectionManager::class.java)
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            },
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) {
            Text("启动悬浮窗（请求截屏授权）")
        }
    }
}
