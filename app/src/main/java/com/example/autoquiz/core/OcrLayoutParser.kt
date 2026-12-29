package com.example.autoquiz.core

import android.graphics.Bitmap
import android.graphics.PointF
import com.example.autoquiz.model.OcrLine
import com.example.autoquiz.model.ParsedScreen
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.tasks.await

class OcrLayoutParser {
    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    suspend fun parse(bitmap: Bitmap): ParsedScreen {
        val height = bitmap.height
        val topCutoff = (height * 0.055f).toInt()
        val bottomCutoff = (height * 0.96f).toInt()

        val visionText = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        val lines = mutableListOf<OcrLine>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (box.centerY() in topCutoff..bottomCutoff && line.text.isNotBlank()) {
                    lines.add(OcrLine(line.text.trim(), box))
                }
            }
        }
        lines.sortWith(compareBy({ it.rect.top / 25 }, { it.rect.left }))

        val fullText = lines.joinToString("\n") { it.text }
        val optionPoints = linkedMapOf<String, PointF>()
        val inputFallbackPoints = mutableListOf<PointF>()
        var nextBtn: PointF? = null
        var hasSubmitBtn = false

        val optionRegex = Regex("^([A-H])([\\.、:：\\s]|$)")
        val blankHintRegex = Regex("第\\s*[0-9一二三四五六七八九十]+\\s*空|请输入|请填写|在此输入|作答区|答[:：]")

        for (line in lines) {
            val t = line.text

            if (line.rect.centerY() > height * 0.65f) {
                if (t.contains("下一题")) {
                    nextBtn = line.center
                    continue
                }
                if (t == "提交" || t == "交卷" || t.contains("提交试卷") || t.contains("整卷预览")) {
                    hasSubmitBtn = true
                    continue
                }
            }

            val match = optionRegex.find(t)
            if (match != null) {
                val letter = match.groupValues[1]
                optionPoints.putIfAbsent(letter, line.center)
            }

            when {
                t == "正确" || t == "对" || t.startsWith("A.正确") || t.startsWith("A.对") -> {
                    optionPoints.putIfAbsent("正确", line.center)
                    optionPoints.putIfAbsent("对", line.center)
                }
                t == "错误" || t == "错" || t.startsWith("B.错误") || t.startsWith("B.错") -> {
                    optionPoints.putIfAbsent("错误", line.center)
                    optionPoints.putIfAbsent("错", line.center)
                }
            }

            if (blankHintRegex.containsMatchIn(t)) {
                inputFallbackPoints.add(PointF(line.rect.exactCenterX(), line.rect.bottom + 45f))
            }
        }

        val typeHint = when {
            fullText.contains("多选") -> "多选题"
            fullText.contains("判断") -> "判断题"
            fullText.contains("填空") -> "填空题"
            fullText.contains("简答") || fullText.contains("论述") || fullText.contains("计算题") || fullText.contains("分析题") -> "简答题"
            fullText.contains("单选") -> "单选题"
            else -> "未知题型（请自行判断）"
        }

        return ParsedScreen(
            fullText = fullText,
            detectedTypeHint = typeHint,
            optionPoints = optionPoints,
            inputFallbackPoints = inputFallbackPoints,
            nextButtonPoint = nextBtn,
            hasSubmitOnly = hasSubmitBtn && nextBtn == null
        )
    }
}
