package com.example.autoquiz.core

import android.graphics.Bitmap
import android.graphics.PointF
import com.example.autoquiz.model.OcrLine
import com.example.autoquiz.model.ParsedScreen
import com.example.autoquiz.model.QuestionBlock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.tasks.await
import kotlin.math.abs

class OcrLayoutParser {
    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    private data class VisualRow(
        val lines: List<OcrLine>
    ) {
        val text: String = lines.joinToString(" ") { it.text }
        val top: Float = lines.minOf { it.rect.top }.toFloat()
        val bottom: Float = lines.maxOf { it.rect.bottom }.toFloat()
        val centerY: Float = (top + bottom) / 2f
        val firstLine: OcrLine = lines.first()
    }

    private data class RawBlock(
        val questionNumber: String?,
        val rows: MutableList<VisualRow>
    )

    suspend fun parse(bitmap: Bitmap): ParsedScreen {
        val width = bitmap.width
        val height = bitmap.height
        val topCutoff = (height * 0.055f).toInt()
        val bottomCutoff = (height * 0.96f).toInt()

        val visionText = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        val rawLines = mutableListOf<OcrLine>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val t = normalizeCircledLetters(line.text.trim())
                if (box.centerY() !in topCutoff..bottomCutoff || t.isBlank()) continue
                if (t == "写笔记") continue
                if (box.centerY() < height * 0.11f && (t == "章节" || t == "讨论" || t == "返回")) continue
                rawLines.add(OcrLine(t, box))
            }
        }

        val rows = groupIntoVisualRows(rawLines, height)
        val contentRows = mutableListOf<VisualRow>()
        var nextBtn: PointF? = null
        var hasSubmitBtn = false
        var hasBottomAnchor = false

        for (row in rows) {
            val t = row.text.trim()
            if (row.centerY > height * 0.65f) {
                if (t.contains("下一题")) {
                    nextBtn = row.firstLine.center
                    continue
                }
                if (t == "提交" || t == "交卷" || t.contains("提交试卷") ||
                    t.contains("整卷预览") || t.contains("暂时保存") || t.contains("提交作业")
                ) {
                    hasSubmitBtn = true
                    hasBottomAnchor = true
                    continue
                }
            }
            contentRows.add(row)
        }

        val fullText = contentRows.joinToString("\n") { it.text }
        val flatOptions = linkedMapOf<String, PointF>()
        val flatInputs = mutableListOf<PointF>()
        extractOptionsAndInputs(contentRows, width, flatOptions, flatInputs)

        val blocks = buildQuestionBlocks(contentRows, width, height, hasBottomAnchor)
        val overallTypeHint = detectTypeHint(fullText)

        return ParsedScreen(
            fullText = fullText,
            detectedTypeHint = overallTypeHint,
            optionPoints = flatOptions,
            inputFallbackPoints = flatInputs,
            nextButtonPoint = nextBtn,
            hasSubmitOnly = hasSubmitBtn && nextBtn == null,
            hasBottomAnchor = hasBottomAnchor,
            blocks = blocks
        )
    }

    private fun normalizeCircledLetters(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in 'Ⓐ'..'Ⓗ' -> sb.append(('A'.code + (ch.code - 'Ⓐ'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun groupIntoVisualRows(lines: List<OcrLine>, screenHeight: Int): List<VisualRow> {
        if (lines.isEmpty()) return emptyList()
        val sorted = lines.sortedBy { it.rect.centerY() }
        val rowThreshold = maxOf(22f, screenHeight * 0.013f)
        val groups = mutableListOf<MutableList<OcrLine>>()

        for (line in sorted) {
            val lastGroup = groups.lastOrNull()
            if (lastGroup != null) {
                val avgY = lastGroup.map { it.rect.centerY() }.average().toFloat()
                if (abs(line.rect.centerY() - avgY) <= rowThreshold) {
                    lastGroup.add(line)
                    continue
                }
            }
            groups.add(mutableListOf(line))
        }

        return groups.map { group ->
            VisualRow(group.sortedBy { it.rect.left })
        }
    }

    private fun buildQuestionBlocks(
        rows: List<VisualRow>,
        width: Int,
        height: Int,
        hasBottomAnchor: Boolean
    ): List<QuestionBlock> {
        if (rows.isEmpty()) return emptyList()

        val strongHeaderRegex = Regex(
            "^(\\d{1,3})\\s*[.、,，．]?\\s*[\\[【(（]\\s*(单选|多选|判断|填空|简答|论述|计算|分析|名词解释|阅读|完形|主观|客观)"
        )
        val generalHeaderRegex = Regex("^(\\d{1,3})\\s*[.、．]\\s*(?!\\d)([^\\s].{2,})")

        val rawBlocks = mutableListOf<RawBlock>()
        val preamble = mutableListOf<VisualRow>()

        for (row in rows) {
            val t = row.text.trim()
            val strongMatch = strongHeaderRegex.find(t)
            val generalMatch = if (strongMatch == null && !t.contains("章节测验") && !t.contains("随堂测验")) {
                generalHeaderRegex.find(t)
            } else {
                null
            }
            val headerMatch = strongMatch ?: generalMatch

            if (headerMatch != null) {
                val qNum = headerMatch.groupValues[1]
                rawBlocks.add(RawBlock(qNum, mutableListOf(row)))
            } else {
                if (rawBlocks.isEmpty()) {
                    preamble.add(row)
                } else {
                    rawBlocks.last().rows.add(row)
                }
            }
        }

        if (rawBlocks.isEmpty()) {
            val opts = linkedMapOf<String, PointF>()
            val inputs = mutableListOf<PointF>()
            extractOptionsAndInputs(preamble, width, opts, inputs)
            val text = preamble.joinToString("\n") { it.text }
            val typeHint = detectTypeHint(text)
            return listOf(
                QuestionBlock(
                    id = "Q1",
                    questionNumber = null,
                    stemSignature = buildStemSignature(preamble, width),
                    detectedTypeHint = typeHint,
                    text = text,
                    optionPoints = opts,
                    inputFallbackPoints = inputs,
                    topY = preamble.first().top,
                    bottomY = preamble.last().bottom,
                    isLikelyComplete = true
                )
            )
        }

        return rawBlocks.mapIndexed { idx, raw ->
            val opts = linkedMapOf<String, PointF>()
            val inputs = mutableListOf<PointF>()
            extractOptionsAndInputs(raw.rows, width, opts, inputs)

            val blockText = raw.rows.joinToString("\n") { it.text }
            val typeHint = detectTypeHint(blockText)
            val topY = raw.rows.first().top
            val bottomY = raw.rows.last().bottom
            val isLast = idx == rawBlocks.lastIndex
            val isChoice = typeHint != "填空题" && typeHint != "简答题"

            val complete = if (!isLast) {
                if (isChoice) opts.size >= 2 else true
            } else {
                when {
                    hasBottomAnchor -> if (isChoice) opts.size >= 2 else true
                    typeHint == "判断题" -> {
                        ((opts.containsKey("正确") && opts.containsKey("错误")) || opts.size >= 2) &&
                            bottomY < height * 0.92f
                    }
                    isChoice -> opts.size >= 4 && bottomY < height * 0.92f
                    else -> inputs.isNotEmpty() && bottomY < height * 0.88f
                }
            }

            QuestionBlock(
                id = "Q${idx + 1}",
                questionNumber = raw.questionNumber,
                stemSignature = buildStemSignature(raw.rows, width),
                detectedTypeHint = typeHint,
                text = blockText,
                optionPoints = opts,
                inputFallbackPoints = inputs,
                topY = topY,
                bottomY = bottomY,
                isLikelyComplete = complete
            )
        }
    }

    private fun extractOptionsAndInputs(
        rows: List<VisualRow>,
        screenWidth: Int,
        optionPoints: MutableMap<String, PointF>,
        inputFallbackPoints: MutableList<PointF>
    ) {
        val optionRegex = Regex("^[(（\\[【]?\\s*([A-H])(?:[.、:：)）\\]】\\s]|$)")
        val blankHintRegex = Regex("第\\s*[0-9一二三四五六七八九十]+\\s*空|请输入|请填写|在此输入|作答区|答[:：]")

        for (row in rows) {
            val t = row.text.trim()
            val firstBox = row.firstLine.rect
            val safeTapPoint = PointF(
                minOf(firstBox.exactCenterX(), screenWidth * 0.42f),
                firstBox.exactCenterY()
            )

            val match = optionRegex.find(t)
            if (match != null && firstBox.left < screenWidth * 0.35f) {
                val letter = match.groupValues[1]
                optionPoints.putIfAbsent(letter, safeTapPoint)

                val body = t.removePrefix(match.value).trim()
                if (isTrueText(body)) {
                    optionPoints.putIfAbsent("正确", safeTapPoint)
                    optionPoints.putIfAbsent("对", safeTapPoint)
                } else if (isFalseText(body)) {
                    optionPoints.putIfAbsent("错误", safeTapPoint)
                    optionPoints.putIfAbsent("错", safeTapPoint)
                }
            } else {
                when {
                    isTrueText(t) -> {
                        optionPoints.putIfAbsent("正确", safeTapPoint)
                        optionPoints.putIfAbsent("对", safeTapPoint)
                    }
                    isFalseText(t) -> {
                        optionPoints.putIfAbsent("错误", safeTapPoint)
                        optionPoints.putIfAbsent("错", safeTapPoint)
                    }
                }
            }

            if (blankHintRegex.containsMatchIn(t)) {
                inputFallbackPoints.add(PointF(screenWidth * 0.45f, row.bottom + 45f))
            }
        }
    }

    private fun isTrueText(s: String): Boolean {
        val v = s.trim().uppercase()
        return v == "正确" || v == "对" || v == "√" || v == "TRUE" || v == "T"
    }

    private fun isFalseText(s: String): Boolean {
        val v = s.trim().uppercase()
        return v == "错误" || v == "错" || v == "×" || v == "FALSE" || v == "F"
    }

    private fun buildStemSignature(rows: List<VisualRow>, screenWidth: Int): String {
        val optionRegex = Regex("^[(（\\[【]?\\s*([A-H])(?:[.、:：)）\\]】\\s]|$)")
        val stemLines = mutableListOf<String>()
        for (row in rows) {
            val t = row.text.trim()
            if (optionRegex.containsMatchIn(t) && row.firstLine.rect.left < screenWidth * 0.35f) {
                break
            }
            stemLines.add(t)
        }
        val clean = stemLines.joinToString("")
            .replace(Regex("[\\s\\p{Punct}，。？！；：（）【】《》、]"), "")
        return clean.take(24)
    }

    private fun detectTypeHint(text: String): String = when {
        text.contains("多选") -> "多选题"
        text.contains("判断") -> "判断题"
        text.contains("填空") -> "填空题"
        text.contains("简答") || text.contains("论述") || text.contains("计算题") || text.contains("分析题") -> "简答题"
        text.contains("单选") -> "单选题"
        else -> "未知题型（请自行判断）"
    }
}
