package com.example.autoquiz.core

import android.graphics.Bitmap
import android.util.Base64
import com.example.autoquiz.model.AiAnswer
import com.example.autoquiz.model.BatchAiAnswer
import com.example.autoquiz.model.DEFAULT_SHORT_ANSWER_PREFIX
import com.example.autoquiz.model.ModelConfig
import com.example.autoquiz.model.ParsedScreen
import com.example.autoquiz.model.QuestionBlock
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class LlmClient {
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private fun effectiveShortAnswerPrefix(config: ModelConfig): String {
        return config.shortAnswerPrefix.trim().ifBlank { DEFAULT_SHORT_ANSWER_PREFIX }
    }

    private fun buildSingleSystemPrompt(config: ModelConfig): String {
        val shortRule = if (config.conciseShortAnswer) {
            val prefix = effectiveShortAnswerPrefix(config)
            "4. 简答/论述/名词解释/计算题：严格遵循前置条件【$prefix】，在 text_answers 填入 1 条极简纯文本核心答案（禁废话、禁Markdown符号）；choice_answers 置空数组。"
        } else {
            "4. 简答/论述/计算题：text_answers 填入 1 条条理清晰、分点精炼的完整答案文本；choice_answers 置空数组。"
        }
        return """
            你是一个精准的大学课程解题助手。请根据用户提供的题目内容（文字或图片）作答，并严格仅输出一段合法 JSON，不要包含 Markdown 代码块或任何多余文字。
            JSON 字段规范：
            {
              "id": "Q1",
              "question_type": "single" | "multiple" | "judge" | "fill_blank" | "short_answer",
              "choice_answers": ["A"],
              "text_answers": ["第一空内容", "第二空内容"],
              "brief_reason": "不超过25字的简短依据"
            }
            规则：
            1. 单选/多选题：choice_answers 填选项大写字母，如 ["A"] 或 ["A","C"]；text_answers 置空数组。
            2. 判断题：choice_answers 填 ["正确"] 或 ["错误"]；text_answers 置空数组。
            3. 填空题：text_answers 按空格顺序填入最精简的标准答案（不含“第1空”前缀）；choice_answers 置空数组。
            $shortRule
        """.trimIndent()
    }

    private fun buildBatchSystemPrompt(config: ModelConfig): String {
        val shortRule = if (config.conciseShortAnswer) {
            val prefix = effectiveShortAnswerPrefix(config)
            "5. 简答/论述/名词解释/计算题：严格遵循前置条件【$prefix】，在 text_answers 填入 1 条极简纯文本核心答案（禁废话、禁Markdown符号）；choice_answers 置空数组。"
        } else {
            "5. 简答/论述/计算题：text_answers 填入 1 条分点精炼的完整答案；choice_answers 置空数组。"
        }
        return """
            你是一个精准的大学课程解题助手。用户会按顺序提供同一屏幕内的多道题目（每道题带有唯一编号如 Q1、Q2）。请逐题解答，并严格仅输出一段合法 JSON，不要包含 Markdown 代码块或任何多余文字。
            JSON 字段规范：
            {
              "items": [
                {
                  "id": "Q1",
                  "question_type": "single" | "multiple" | "judge" | "fill_blank" | "short_answer",
                  "choice_answers": ["A"],
                  "text_answers": [],
                  "brief_reason": "不超过15字依据"
                }
              ]
            }
            规则：
            1. items 数组中必须严格按输入题目的 id（如 "Q1"、"Q2"）逐一对应返回。
            2. 单选/多选题：choice_answers 填大写字母，如 ["A"] 或 ["A","C"]；text_answers 置空数组。
            3. 判断题：choice_answers 填 ["正确"] 或 ["错误"]；text_answers 置空数组。
            4. 填空题：text_answers 按空格顺序填入精简标准答案；choice_answers 置空数组。
            $shortRule
        """.trimIndent()
    }

    suspend fun solve(
        config: ModelConfig,
        screen: ParsedScreen,
        bitmap: Bitmap?
    ): AiAnswer = withContext(Dispatchers.IO) {
        val isLikelyShort = screen.detectedTypeHint == "简答题" ||
            (screen.detectedTypeHint != "填空题" && screen.optionPoints.isEmpty())

        val userPromptText = buildString {
            if (config.conciseShortAnswer && isLikelyShort) {
                appendLine("【简答题前置条件】${effectiveShortAnswerPrefix(config)}")
            }
            appendLine("检测到的题型线索：${screen.detectedTypeHint}")
            appendLine("页面识别到的选项标签：${screen.optionPoints.keys.joinToString(", ")}")
            appendLine("OCR 题目文本如下：")
            appendLine(screen.fullText)
        }
        val rawContent = sendRequest(config, buildSingleSystemPrompt(config), userPromptText, bitmap)
        sanitizeAnswerIfNeeded(parseSingleJson(rawContent), config)
    }

    suspend fun solveBatch(
        config: ModelConfig,
        blocks: List<QuestionBlock>,
        bitmap: Bitmap?
    ): List<AiAnswer> = withContext(Dispatchers.IO) {
        val hasShortBlock = blocks.any { b ->
            b.detectedTypeHint == "简答题" || (b.detectedTypeHint != "填空题" && b.optionPoints.isEmpty())
        }
        val userPromptText = buildString {
            if (config.conciseShortAnswer && hasShortBlock) {
                appendLine("【简答题前置条件】${effectiveShortAnswerPrefix(config)}")
            }
            appendLine("请按顺序解答以下 ${blocks.size} 道完整题目，并严格使用 Q1..Q${blocks.size} 作为 id：")
            blocks.forEachIndexed { idx, b ->
                val batchId = "Q${idx + 1}"
                val origNum = b.questionNumber?.let { " | 原题号: $it" }.orEmpty()
                val shortTag = if (config.conciseShortAnswer &&
                    (b.detectedTypeHint == "简答题" || (b.detectedTypeHint != "填空题" && b.optionPoints.isEmpty()))
                ) {
                    " | 作答要求: 严格精简回答"
                } else {
                    ""
                }
                appendLine("=== 题目ID: $batchId$origNum | 题型线索: ${b.detectedTypeHint}$shortTag | 识别到的选项: ${b.optionPoints.keys.joinToString(", ")} ===")
                appendLine(b.text)
                appendLine()
            }
        }
        val rawContent = sendRequest(config, buildBatchSystemPrompt(config), userPromptText, bitmap)
        parseBatchJson(rawContent).map { sanitizeAnswerIfNeeded(it, config) }
    }

    private fun sanitizeAnswerIfNeeded(ai: AiAnswer, config: ModelConfig): AiAnswer {
        if (!config.conciseShortAnswer) return ai
        val t = ai.safeType
        val isShort = t in setOf("short_answer", "essay", "subjective", "简答", "简答题", "论述题", "计算题")
        if (!isShort || ai.text_answers.isNullOrEmpty()) return ai

        val cleaned = ai.safeTexts.map { stripMarkdownNoise(it) }.filter { it.isNotEmpty() }
        return ai.copy(text_answers = cleaned)
    }

    private fun stripMarkdownNoise(text: String): String {
        return text
            .replace(Regex("\\*\\*([\\s\\S]*?)\\*\\*"), "$1")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s+"), "")
            .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
            .replace("`", "")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    suspend fun testConnection(config: ModelConfig): String = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val payload = JsonObject().apply {
            addProperty("model", config.modelId.trim())
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "回复OK")
                })
            })
            addProperty("max_tokens", 16)
        }
        val reply = executeChatCompletion(config, payload)
        val cost = System.currentTimeMillis() - start
        "连接成功 (${cost}ms)：${reply.trim().take(24)}"
    }

    private fun resolveEndpoint(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/chat/completions")) trimmed else "$trimmed/chat/completions"
    }

    private fun sendRequest(
        config: ModelConfig,
        systemPrompt: String,
        userPromptText: String,
        bitmap: Bitmap?
    ): String {
        val messages = JsonArray()
        messages.add(JsonObject().apply {
            addProperty("role", "system")
            addProperty("content", systemPrompt)
        })

        val userMessage = JsonObject().apply {
            addProperty("role", "user")
            if (config.enableVision && bitmap != null) {
                val contentArray = JsonArray()
                contentArray.add(JsonObject().apply {
                    addProperty("type", "text")
                    addProperty("text", "请结合截图中的公式、图表与文字精准作答。\n$userPromptText")
                })
                contentArray.add(JsonObject().apply {
                    addProperty("type", "image_url")
                    add("image_url", JsonObject().apply {
                        addProperty("url", "data:image/jpeg;base64,${encodeBitmapToBase64(bitmap)}")
                    })
                })
                add("content", contentArray)
            } else {
                addProperty("content", userPromptText)
            }
        }
        messages.add(userMessage)

        val payload = JsonObject().apply {
            addProperty("model", config.modelId.trim())
            add("messages", messages)
            addProperty("temperature", 0.1)
        }
        return executeChatCompletion(config, payload)
    }

    private fun executeChatCompletion(config: ModelConfig, payload: JsonObject): String {
        val url = resolveEndpoint(config.baseUrl)
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${config.apiKey.trim()}")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${bodyStr.take(160)}")
            }
            val root = gson.fromJson(bodyStr, JsonObject::class.java)
            val choices = root.getAsJsonArray("choices")
                ?: throw IllegalStateException("响应缺少 choices 字段")
            if (choices.size() == 0) {
                throw IllegalStateException("模型返回空结果")
            }
            val message = choices.get(0).asJsonObject.getAsJsonObject("message")
                ?: throw IllegalStateException("响应缺少 message 字段")
            val contentElem = message.get("content")
            if (contentElem == null || contentElem.isJsonNull) {
                throw IllegalStateException("模型返回的 content 为空")
            }
            return contentElem.asString
        }
    }

    private fun cleanRawOutput(raw: String): String {
        return raw
            .replace(Regex("<think>[\\s\\S]*?</think>"), "")
            .replace(Regex("```(?:json)?", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
    }

    private fun parseSingleJson(raw: String): AiAnswer {
        val cleaned = cleanRawOutput(raw)
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start == -1 || end <= start) {
            throw IllegalArgumentException("模型未返回有效 JSON：${cleaned.take(100)}")
        }
        return gson.fromJson(cleaned.substring(start, end + 1), AiAnswer::class.java)
    }

    private fun parseBatchJson(raw: String): List<AiAnswer> {
        val cleaned = cleanRawOutput(raw)
        val objStart = cleaned.indexOf('{')
        val objEnd = cleaned.lastIndexOf('}')
        val arrStart = cleaned.indexOf('[')
        val arrEnd = cleaned.lastIndexOf(']')

        if (arrStart != -1 && arrEnd > arrStart && (objStart == -1 || arrStart < objStart)) {
            val listType = object : TypeToken<List<AiAnswer>>() {}.type
            val parsed = runCatching {
                gson.fromJson<List<AiAnswer>>(cleaned.substring(arrStart, arrEnd + 1), listType)
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) return parsed
        }

        if (objStart != -1 && objEnd > objStart) {
            val slice = cleaned.substring(objStart, objEnd + 1)
            val batch = runCatching { gson.fromJson(slice, BatchAiAnswer::class.java) }.getOrNull()
            if (batch != null && batch.safeItems.isNotEmpty()) return batch.safeItems

            val single = runCatching { gson.fromJson(slice, AiAnswer::class.java) }.getOrNull()
            if (single != null && (single.safeChoices.isNotEmpty() || single.safeTexts.isNotEmpty())) {
                return listOf(single)
            }
        }

        if (arrStart != -1 && arrEnd > arrStart) {
            val listType = object : TypeToken<List<AiAnswer>>() {}.type
            val parsed = runCatching {
                gson.fromJson<List<AiAnswer>>(cleaned.substring(arrStart, arrEnd + 1), listType)
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) return parsed
        }

        throw IllegalArgumentException("批量答案 JSON 解析失败：${cleaned.take(100)}")
    }

    private fun encodeBitmapToBase64(bitmap: Bitmap): String {
        val maxWidth = 1080
        val scaled = if (bitmap.width > maxWidth) {
            val targetH = (bitmap.height * (maxWidth.toFloat() / bitmap.width)).toInt()
            Bitmap.createScaledBitmap(bitmap, maxWidth, targetH, true)
        } else {
            bitmap
        }
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 75, stream)
        if (scaled != bitmap) scaled.recycle()
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }
}
