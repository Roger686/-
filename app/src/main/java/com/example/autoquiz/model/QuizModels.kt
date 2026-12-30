package com.example.autoquiz.model

import android.graphics.PointF
import android.graphics.Rect

const val DEFAULT_SHORT_ANSWER_PREFIX =
    "精简回答：直击核心得分点，去掉铺垫和废话，纯文本输出（禁止使用**、#等Markdown符号），控制在80字以内。"

data class ModelConfig(
    val baseUrl: String = "https://api.deepseek.com/v1",
    val apiKey: String = "",
    val modelId: String = "deepseek-chat",
    val enableVision: Boolean = false,
    val skipAnswered: Boolean = true,
    val auditAfterFinish: Boolean = true,
    val conciseShortAnswer: Boolean = true,
    val shortAnswerPrefix: String = DEFAULT_SHORT_ANSWER_PREFIX
)

data class OcrElement(
    val text: String,
    val rect: Rect
)

data class OcrLine(
    val text: String,
    val rect: Rect,
    val firstElementRect: Rect = rect,
    val elements: List<OcrElement> = emptyList()
) {
    val center: PointF get() = PointF(rect.exactCenterX(), rect.exactCenterY())
}

data class QuestionBlock(
    val id: String,
    val questionNumber: String?,
    val stemSignature: String,
    val optionASignature: String = "",
    val detectedTypeHint: String,
    val text: String,
    val optionPoints: Map<String, PointF>,
    val optionTexts: Map<String, String> = emptyMap(),
    val selectedOptions: Set<String> = emptySet(),
    val inputFallbackPoints: List<PointF>,
    val topY: Float,
    val bottomY: Float,
    val isLikelyComplete: Boolean
) {
    val isVisuallyAnswered: Boolean get() = selectedOptions.isNotEmpty()
}

data class ParsedScreen(
    val fullText: String,
    val detectedTypeHint: String,
    val optionPoints: Map<String, PointF>,
    val optionTexts: Map<String, String> = emptyMap(),
    val selectedOptions: Set<String> = emptySet(),
    val inputFallbackPoints: List<PointF>,
    val nextButtonPoint: PointF?,
    val hasSubmitOnly: Boolean,
    val hasBottomAnchor: Boolean,
    val navBarVisible: Boolean = false,
    val progressCurrent: Int? = null,
    val progressTotal: Int? = null,
    val blocks: List<QuestionBlock> = emptyList()
)

data class AiAnswer(
    val id: String? = "Q1",
    val question_type: String? = "single",
    val choice_answers: List<String>? = null,
    val text_answers: List<String>? = null,
    val brief_reason: String? = null
) {
    val safeId: String get() = id?.trim().takeUnless { it.isNullOrEmpty() } ?: "Q1"
    val safeType: String get() = question_type?.trim()?.lowercase().takeUnless { it.isNullOrEmpty() } ?: "single"
    val safeChoices: List<String> get() = choice_answers.orEmpty().mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
    val safeTexts: List<String> get() = text_answers.orEmpty().mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
    val safeReason: String get() = brief_reason?.trim().orEmpty()
}

data class BatchAiAnswer(
    val items: List<AiAnswer>? = null
) {
    val safeItems: List<AiAnswer> get() = items.orEmpty()
}
