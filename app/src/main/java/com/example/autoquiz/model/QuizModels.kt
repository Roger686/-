package com.example.autoquiz.model

import android.graphics.PointF
import android.graphics.Rect

data class ModelConfig(
    val baseUrl: String = "https://api.deepseek.com/v1",
    val apiKey: String = "",
    val modelId: String = "deepseek-chat",
    val enableVision: Boolean = false
)

data class OcrLine(
    val text: String,
    val rect: Rect
) {
    val center: PointF get() = PointF(rect.exactCenterX(), rect.exactCenterY())
}

data class QuestionBlock(
    val id: String,
    val questionNumber: String?,
    val stemSignature: String,
    val detectedTypeHint: String,
    val text: String,
    val optionPoints: Map<String, PointF>,
    val inputFallbackPoints: List<PointF>,
    val topY: Float,
    val bottomY: Float,
    val isLikelyComplete: Boolean
)

data class ParsedScreen(
    val fullText: String,
    val detectedTypeHint: String,
    val optionPoints: Map<String, PointF>,
    val inputFallbackPoints: List<PointF>,
    val nextButtonPoint: PointF?,
    val hasSubmitOnly: Boolean,
    val hasBottomAnchor: Boolean,
    val blocks: List<QuestionBlock> = emptyList()
)

data class AiAnswer(
    val id: String = "Q1",
    val question_type: String = "single",
    val choice_answers: List<String> = emptyList(),
    val text_answers: List<String> = emptyList(),
    val brief_reason: String = ""
)

data class BatchAiAnswer(
    val items: List<AiAnswer> = emptyList()
)
