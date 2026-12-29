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

data class ParsedScreen(
    val fullText: String,
    val detectedTypeHint: String,
    val optionPoints: Map<String, PointF>,
    val inputFallbackPoints: List<PointF>,
    val nextButtonPoint: PointF?,
    val hasSubmitOnly: Boolean
)

data class AiAnswer(
    val question_type: String = "single",
    val choice_answers: List<String> = emptyList(),
    val text_answers: List<String> = emptyList(),
    val brief_reason: String = ""
)
