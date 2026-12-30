package com.example.autoquiz.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import com.example.autoquiz.model.OcrElement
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

    private val nextBtnRegex = Regex("下\\s*[一1lI|—\\-]?\\s*[题題]")
    private val prevBtnRegex = Regex("上\\s*[一1lI|—\\-]?\\s*[题題]")
    private val progressRegex = Regex("^(\\d{1,3})\\s*/\\s*(\\d{1,3})$")

    // 兼容：A 贸易服务 / A贸易服务(无空格) / c 多媒体(小写) / (A) / A.Internet / A100万元，同时不误匹配 Internet / HTTP 等英文单词
    private val optionRegex = Regex(
        "^[(（\\[【]?\\s*([A-Ha-h])(?:[.、,，:：)）\\]】\\s]+|$|(?=[\\u4E00-\\u9FFF0-9《（【“‘\\-+]))"
    )
    private val blankHintRegex = Regex("第\\s*[0-9一二三四五六七八九十]+\\s*空|请输入|请填写|在此输入|作答区|答[:：]")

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

    private data class ExtractedOptions(
        val points: LinkedHashMap<String, PointF>,
        val texts: LinkedHashMap<String, String>,
        val selected: LinkedHashSet<String>,
        val inputFallbacks: MutableList<PointF>
    )

    suspend fun parse(bitmap: Bitmap): ParsedScreen {
        val width = bitmap.width
        val height = bitmap.height
        val topCutoff = (height * 0.102f).toInt()
        val bottomCutoff = (height * 0.945f).toInt()

        val visionText = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        val rawLines = mutableListOf<OcrLine>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val t = normalizeCircledLetters(line.text.trim())
                if (box.centerY() !in topCutoff..bottomCutoff || t.isBlank()) continue
                if (t == "写笔记") continue

                val elems = line.elements.mapNotNull { el ->
                    val eb = el.boundingBox ?: return@mapNotNull null
                    val et = normalizeCircledLetters(el.text.trim())
                    if (et.isBlank()) null else OcrElement(et, eb)
                }
                val firstElemBox = elems.firstOrNull()?.rect ?: box
                rawLines.add(OcrLine(t, box, firstElemBox, elems))
            }
        }

        val rows = groupIntoVisualRows(rawLines, height)
        val contentRows = mutableListOf<VisualRow>()

        var nextBtn: PointF? = null
        var hasSubmitBtn = false
        var hasBottomAnchor = false
        var navBarVisible = false
        var prevBtnRect: Rect? = null
        var cardBtnRect: Rect? = null
        var progressCurrent: Int? = null
        var progressTotal: Int? = null

        for (row in rows) {
            val rowText = row.text.trim()

            if (row.centerY > height * 0.25f) {
                val matchedNext = findNextButtonPointInRow(row, width)
                if (matchedNext != null) {
                    nextBtn = matchedNext
                    navBarVisible = true
                }

                var isNavRow = matchedNext != null
                for (line in row.lines) {
                    val lt = line.text.trim()
                    if (prevBtnRegex.containsMatchIn(lt)) {
                        prevBtnRect = line.rect
                        navBarVisible = true
                        isNavRow = true
                    }
                    if (lt.contains("答题卡")) {
                        cardBtnRect = line.rect
                        navBarVisible = true
                        isNavRow = true
                    }
                    val pm = progressRegex.find(lt)
                    if (pm != null && line.rect.centerX() in (width * 0.25f).toInt()..(width * 0.75f).toInt()) {
                        progressCurrent = pm.groupValues[1].toIntOrNull()
                        progressTotal = pm.groupValues[2].toIntOrNull()
                        isNavRow = true
                    }
                    if (isSubmitText(lt) && row.centerY > height * 0.35f) {
                        hasSubmitBtn = true
                        hasBottomAnchor = true
                        navBarVisible = true
                        isNavRow = true
                    }
                }

                if (isNavRow && isPureNavRow(rowText, row.lines)) {
                    continue
                }
            }

            contentRows.add(row)
        }

        val notLast = (progressCurrent == null || progressTotal == null || progressCurrent < progressTotal)
        if (nextBtn == null && !hasSubmitBtn && cardBtnRect != null && notLast) {
            if (prevBtnRect != null && abs(cardBtnRect.centerY() - prevBtnRect.centerY()) < height * 0.08f) {
                val navY = prevBtnRect.exactCenterY()
                val symX = (width - prevBtnRect.exactCenterX()).coerceIn(width * 0.74f, width * 0.88f)
                nextBtn = PointF(symX, navY)
            } else if (progressCurrent != null && progressTotal != null && progressCurrent < progressTotal) {
                nextBtn = PointF(width * 0.83f, (cardBtnRect.exactCenterY() - height * 0.008f).coerceAtLeast(height * 0.25f))
            }
        }

        if (nextBtn != null) {
            val inCard = cardBtnRect != null &&
                nextBtn.x in (cardBtnRect.left - width * 0.06f)..(cardBtnRect.right + width * 0.06f) &&
                abs(nextBtn.y - cardBtnRect.exactCenterY()) < height * 0.05f
            val inPrev = prevBtnRect != null &&
                nextBtn.x <= prevBtnRect.right + width * 0.04f &&
                abs(nextBtn.y - prevBtnRect.exactCenterY()) < height * 0.05f
            if (inCard || inPrev) {
                nextBtn = if (!hasSubmitBtn && notLast && (prevBtnRect != null || cardBtnRect != null)) {
                    val safeY = prevBtnRect?.exactCenterY() ?: cardBtnRect!!.exactCenterY()
                    PointF(width * 0.83f, safeY)
                } else {
                    null
                }
            }
        }

        val isAtFinalProgress = progressCurrent != null && progressTotal != null && progressCurrent >= progressTotal
        val fullText = contentRows.joinToString("\n") { it.text }
        val flatExtracted = extractOptionsAndInputs(bitmap, contentRows, width)
        val blocks = buildQuestionBlocks(bitmap, contentRows, width, height)
        val overallTypeHint = detectTypeHint(fullText)

        return ParsedScreen(
            fullText = fullText,
            detectedTypeHint = overallTypeHint,
            optionPoints = flatExtracted.points,
            optionTexts = flatExtracted.texts,
            selectedOptions = flatExtracted.selected,
            inputFallbackPoints = flatExtracted.inputFallbacks,
            nextButtonPoint = nextBtn,
            hasSubmitOnly = (hasSubmitBtn || isAtFinalProgress) && nextBtn == null,
            hasBottomAnchor = hasBottomAnchor,
            navBarVisible = navBarVisible,
            progressCurrent = progressCurrent,
            progressTotal = progressTotal,
            blocks = blocks
        )
    }

    private fun findNextButtonPointInRow(row: VisualRow, screenWidth: Int): PointF? {
        for (line in row.lines.asReversed()) {
            val lt = line.text.trim()
            if (!nextBtnRegex.containsMatchIn(lt)) continue

            val hasOtherNavText = prevBtnRegex.containsMatchIn(lt) || lt.contains("答题卡")
            if (!hasOtherNavText) {
                return line.center
            }

            val matchedElemRects = mutableListOf<Rect>()
            for (el in line.elements) {
                if (nextBtnRegex.containsMatchIn(el.text) ||
                    el.text == "下" || el.text == "一" || el.text == "题" || el.text == "題" || el.text == ">"
                ) {
                    if (el.rect.centerX() > screenWidth * 0.55f) {
                        matchedElemRects.add(el.rect)
                    }
                }
            }
            if (matchedElemRects.isNotEmpty()) {
                val minL = matchedElemRects.minOf { it.left }
                val minT = matchedElemRects.minOf { it.top }
                val maxR = matchedElemRects.maxOf { it.right }
                val maxB = matchedElemRects.maxOf { it.bottom }
                return PointF((minL + maxR) / 2f, (minT + maxB) / 2f)
            }

            val safeX = (line.rect.right - screenWidth * 0.08f)
                .coerceIn(screenWidth * 0.72f, screenWidth * 0.90f)
            return PointF(safeX, line.rect.exactCenterY())
        }
        return null
    }

    private fun isSubmitText(t: String): Boolean {
        return t == "提交" || t == "交卷" || t.contains("提交试卷") ||
            t.contains("整卷预览") || t.contains("暂时保存") || t.contains("提交作业") || t == "交卷并查看结果"
    }

    private fun isPureNavRow(rowText: String, lines: List<OcrLine>): Boolean {
        if (rowText.length > 26) return false
        return lines.all { line ->
            val lt = line.text.trim()
            nextBtnRegex.containsMatchIn(lt) ||
                prevBtnRegex.containsMatchIn(lt) ||
                lt.contains("答题卡") ||
                progressRegex.matches(lt) ||
                isSubmitText(lt) ||
                lt == "<" || lt == ">" || lt == "＜" || lt == "＞"
        }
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
        bitmap: Bitmap,
        rows: List<VisualRow>,
        width: Int,
        height: Int
    ): List<QuestionBlock> {
        if (rows.isEmpty()) return emptyList()

        val strongHeaderRegex = Regex(
            "^(\\d{1,3})\\s*[.、,，．]?\\s*[\\[【(（]?\\s*(单选|多选|判断|填空|简答|论述|计算|分析|名词解释|阅读|完形|主观|客观)"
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
            val ext = extractOptionsAndInputs(bitmap, preamble, width)
            val text = preamble.joinToString("\n") { it.text }
            val typeHint = detectTypeHint(text)
            return listOf(
                QuestionBlock(
                    id = "Q1",
                    questionNumber = null,
                    stemSignature = buildStemSignature(preamble, width),
                    optionASignature = extractOptionASignature(preamble, width),
                    detectedTypeHint = typeHint,
                    text = text,
                    optionPoints = ext.points,
                    optionTexts = ext.texts,
                    selectedOptions = ext.selected,
                    inputFallbackPoints = ext.inputFallbacks,
                    topY = preamble.first().top,
                    bottomY = preamble.last().bottom,
                    isLikelyComplete = true
                )
            )
        }

        val combinedBlocks = mutableListOf<RawBlock>()

        if (preamble.isNotEmpty()) {
            val preExt = extractOptionsAndInputs(bitmap, preamble, width)
            val preStem = buildStemSignature(preamble, width)
            val hasFullHeadOptions = (preExt.points.containsKey("A") && preExt.points.containsKey("B")) ||
                (preExt.points.containsKey("正确") && preExt.points.containsKey("错误"))
            val hasTextArea = preExt.inputFallbacks.isNotEmpty() && preStem.length >= 10
            if ((hasFullHeadOptions && preStem.length >= 6) || hasTextArea) {
                combinedBlocks.add(RawBlock(questionNumber = null, rows = preamble))
            }
        }

        combinedBlocks.addAll(rawBlocks)

        return combinedBlocks.mapIndexed { idx, raw ->
            val ext = extractOptionsAndInputs(bitmap, raw.rows, width)
            val blockText = raw.rows.joinToString("\n") { it.text }
            val typeHint = detectTypeHint(blockText)
            val topY = raw.rows.first().top
            val bottomY = raw.rows.last().bottom
            val isLast = idx == combinedBlocks.lastIndex
            val isChoice = typeHint != "填空题" && typeHint != "简答题"

            val complete = if (!isLast) {
                if (isChoice) ext.points.size >= 2 else true
            } else {
                when {
                    typeHint == "判断题" -> {
                        ((ext.points.containsKey("正确") && ext.points.containsKey("错误")) || ext.points.size >= 2) &&
                            bottomY < height * 0.91f
                    }
                    isChoice -> ext.points.size >= 4 && bottomY < height * 0.91f
                    else -> ext.inputFallbacks.isNotEmpty() && bottomY < height * 0.88f
                }
            }

            QuestionBlock(
                id = "Q${idx + 1}",
                questionNumber = raw.questionNumber,
                stemSignature = buildStemSignature(raw.rows, width),
                optionASignature = extractOptionASignature(raw.rows, width),
                detectedTypeHint = typeHint,
                text = blockText,
                optionPoints = ext.points,
                optionTexts = ext.texts,
                selectedOptions = ext.selected,
                inputFallbackPoints = ext.inputFallbacks,
                topY = topY,
                bottomY = bottomY,
                isLikelyComplete = complete
            )
        }
    }

    private fun extractOptionsAndInputs(
        bitmap: Bitmap,
        rows: List<VisualRow>,
        screenWidth: Int
    ): ExtractedOptions {
        val optionPoints = linkedMapOf<String, PointF>()
        val optionTexts = linkedMapOf<String, String>()
        val selectedOptions = linkedSetOf<String>()
        val inputFallbackPoints = mutableListOf<PointF>()
        val letterRowIndex = mutableMapOf<String, Int>()
        val matchedRows = mutableSetOf<Int>()

        for ((rowIdx, row) in rows.withIndex()) {
            val t = row.text.trim()
            val firstLine = row.firstLine
            val firstBox = firstLine.rect
            val badgeBox = computeLetterBadgeRect(firstLine.firstElementRect)

            val safeTapPoint = PointF(
                minOf(badgeBox.exactCenterX(), screenWidth * 0.42f),
                badgeBox.exactCenterY()
            )

            val match = optionRegex.find(t)
            if (match != null && firstBox.left < screenWidth * 0.35f) {
                val letter = match.groupValues[1].uppercase()
                val body = t.removePrefix(match.value).trim()

                optionPoints[letter] = safeTapPoint
                if (body.isNotEmpty()) optionTexts[letter] = body
                letterRowIndex[letter] = rowIdx
                matchedRows.add(rowIdx)

                val selected = isBadgeFilledWithAccent(bitmap, badgeBox, screenWidth, checkLeftRadio = false)
                if (selected) {
                    selectedOptions.add(letter)
                }

                if (isTrueText(body)) {
                    optionPoints["正确"] = safeTapPoint
                    optionPoints["对"] = safeTapPoint
                    if (selected) selectedOptions.add("正确")
                } else if (isFalseText(body)) {
                    optionPoints["错误"] = safeTapPoint
                    optionPoints["错"] = safeTapPoint
                    if (selected) selectedOptions.add("错误")
                }
            } else {
                when {
                    isTrueText(t) -> {
                        optionPoints["正确"] = safeTapPoint
                        optionPoints["对"] = safeTapPoint
                        matchedRows.add(rowIdx)
                        if (isBadgeFilledWithAccent(bitmap, badgeBox, screenWidth, checkLeftRadio = true)) {
                            selectedOptions.add("正确")
                        }
                    }
                    isFalseText(t) -> {
                        optionPoints["错误"] = safeTapPoint
                        optionPoints["错"] = safeTapPoint
                        matchedRows.add(rowIdx)
                        if (isBadgeFilledWithAccent(bitmap, badgeBox, screenWidth, checkLeftRadio = true)) {
                            selectedOptions.add("错误")
                        }
                    }
                }
            }

            if (blankHintRegex.containsMatchIn(t)) {
                inputFallbackPoints.add(PointF(screenWidth * 0.45f, row.bottom + 45f))
            }
        }

        val rowA = letterRowIndex["A"]
        if (rowA != null) {
            val staleLetters = letterRowIndex.filter { (k, idx) -> k != "A" && idx < rowA }.keys.toList()
            for (k in staleLetters) {
                optionPoints.remove(k)
                optionTexts.remove(k)
                selectedOptions.remove(k)
                letterRowIndex.remove(k)
            }
        }

        // 缺失选项插值恢复（如 OCR 识别出 A、B、D 但漏识圆圈 C 时，按选项列坐标与正文行位置补全 C）
        val orderedLetters = listOf("A", "B", "C", "D", "E", "F")
        val presentIndices = orderedLetters.indices.filter { optionPoints.containsKey(orderedLetters[it]) }
        if (presentIndices.size >= 2) {
            val minIdx = presentIndices.first()
            val maxIdx = presentIndices.last()
            val avgBadgeX = presentIndices.map { optionPoints[orderedLetters[it]]!!.x }.average().toFloat()

            for (missingIdx in (minIdx + 1) until maxIdx) {
                val missingLetter = orderedLetters[missingIdx]
                if (optionPoints.containsKey(missingLetter)) continue

                val prevLetter = orderedLetters[missingIdx - 1]
                val nextLetter = orderedLetters.drop(missingIdx + 1).firstOrNull { optionPoints.containsKey(it) } ?: continue
                val prevPt = optionPoints[prevLetter] ?: continue
                val nextPt = optionPoints[nextLetter] ?: continue
                val gapSteps = orderedLetters.indexOf(nextLetter) - (missingIdx - 1)
                if (gapSteps <= 1 || nextPt.y <= prevPt.y) continue

                val expectedY = prevPt.y + (nextPt.y - prevPt.y) / gapSteps.toFloat()
                val candidateRow = rows.withIndex()
                    .filter { (idx, r) ->
                        idx !in matchedRows &&
                            r.centerY > prevPt.y + 18f &&
                            r.centerY < nextPt.y - 18f &&
                            abs(r.centerY - expectedY) < (nextPt.y - prevPt.y) * 0.45f
                    }
                    .minByOrNull { (_, r) -> abs(r.centerY - expectedY) }

                val inferredY = candidateRow?.value?.centerY ?: expectedY
                val inferredPt = PointF(avgBadgeX, inferredY)
                optionPoints[missingLetter] = inferredPt
                if (candidateRow != null) {
                    optionTexts[missingLetter] = candidateRow.value.text.trim()
                }
                if (isSolidAccentBadgeAt(bitmap, avgBadgeX, inferredY, screenWidth * 0.019f, screenWidth * 0.034f)) {
                    selectedOptions.add(missingLetter)
                }
            }
        }

        return ExtractedOptions(optionPoints, optionTexts, selectedOptions, inputFallbackPoints)
    }

    private fun computeLetterBadgeRect(elemRect: Rect): Rect {
        val h = elemRect.height().coerceAtLeast(16)
        val maxW = (h * 1.45f).toInt()
        return if (elemRect.width() > maxW) {
            Rect(elemRect.left, elemRect.top, elemRect.left + maxW, elemRect.bottom)
        } else {
            elemRect
        }
    }

    private fun isBadgeFilledWithAccent(
        bitmap: Bitmap,
        badgeRect: Rect,
        screenWidth: Int,
        checkLeftRadio: Boolean
    ): Boolean {
        val rInner = screenWidth * 0.019f
        val rOuter = screenWidth * 0.034f
        if (isSolidAccentBadgeAt(bitmap, badgeRect.exactCenterX(), badgeRect.exactCenterY(), rInner, rOuter)) {
            return true
        }

        if (checkLeftRadio && badgeRect.left > screenWidth * 0.09f) {
            val leftCx = badgeRect.left - screenWidth * 0.052f
            if (isSolidAccentBadgeAt(bitmap, leftCx, badgeRect.exactCenterY(), rInner, rOuter)) {
                return true
            }
        }
        return false
    }

    private fun isSolidAccentBadgeAt(
        bitmap: Bitmap,
        cx: Float,
        cy: Float,
        rInner: Float,
        rOuter: Float
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (cx - rOuter).toInt().coerceIn(0, w - 1)
        val x1 = (cx + rOuter).toInt().coerceIn(0, w - 1)
        val y0 = (cy - rOuter).toInt().coerceIn(0, h - 1)
        val y1 = (cy + rOuter).toInt().coerceIn(0, h - 1)
        val rIn2 = rInner * rInner
        val rOut2 = rOuter * rOuter

        val hsv = FloatArray(3)
        var ringTotal = 0
        var ringAccent = 0
        var diskTotal = 0
        var diskAccent = 0

        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val dx = x - cx
                val dy = y - cy
                val d2 = dx * dx + dy * dy
                if (d2 <= rOut2) {
                    Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                    val isAccent = hsv[1] >= 0.35f && hsv[2] >= 0.30f
                    diskTotal++
                    if (isAccent) diskAccent++
                    if (d2 >= rIn2) {
                        ringTotal++
                        if (isAccent) ringAccent++
                    }
                }
                x += 2
            }
            y += 2
        }
        if (ringTotal == 0 || diskTotal == 0) return false
        val ringRatio = ringAccent.toFloat() / ringTotal.toFloat()
        val diskRatio = diskAccent.toFloat() / diskTotal.toFloat()
        return ringRatio >= 0.58f && diskRatio >= 0.50f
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
        val headerPrefixRegex = Regex(
            "^\\d{1,3}\\s*[.、,，．]?\\s*[\\[【(（]?\\s*(?:单选|多选|判断|填空|简答|论述|计算|分析|名词解释|阅读|完形|主观|客观)[题]?\\s*[\\]】)）]?"
        )
        val stemLines = mutableListOf<String>()
        for (row in rows) {
            val t = row.text.trim()
            if (optionRegex.containsMatchIn(t) && row.firstLine.rect.left < screenWidth * 0.35f) {
                break
            }
            stemLines.add(t)
        }
        val stripped = stemLines.joinToString("")
            .replaceFirst(headerPrefixRegex, "")
            .replace(Regex("[\\s\\p{Punct}，。？！；：（）【】《》、]"), "")
        return stripped.take(48)
    }

    private fun extractOptionASignature(rows: List<VisualRow>, screenWidth: Int): String {
        val optARegex = Regex("^[(（\\[【]?\\s*[Aa](?:[.、,，:：)）\\]】\\s]+|$|(?=[\\u4E00-\\u9FFF0-9《（【“‘\\-+]))")
        for (row in rows) {
            val t = row.text.trim()
            val match = optARegex.find(t)
            if (match != null && row.firstLine.rect.left < screenWidth * 0.35f) {
                val body = t.removePrefix(match.value)
                    .replace(Regex("[\\s\\p{Punct}，。？！；：（）【】《》、]"), "")
                return body.take(16)
            }
        }
        return ""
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
