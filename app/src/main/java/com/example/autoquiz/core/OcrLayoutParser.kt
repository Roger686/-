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

    // 兼容：A 贸易服务 / A贸易服务 / c 多媒体 / (A) / [A] / |A| / A.Internet / A100万元，不误匹配 Internet / HTTP 等英文单词
    private val optionRegex = Regex(
        "^[(（\\[【|「〔]?\\s*([A-Ha-h])(?:[.、,，:：)）\\]】|」〕\\s]+|$|(?=[\\u4E00-\\u9FFF0-9《（【“‘\\-+]))"
    )
    private val blankHintRegex = Regex("第\\s*[0-9一二三四五六七八九十]+\\s*空|请输入|请填写|在此输入|作答区|答[:：]")

    // 强题号头：兼容 13.[多选题] / 13。[多选题] / I3.[多选题] / 13.I多选题] / 3. 单选题
    private val strongHeaderRegex = Regex(
        "^([0-9Il|]{1,3})\\s*[.。、,，．:：]?\\s*[\\[【(（「〔|Il]?\\s*(单选|多选|判断|填空|简答|论述|计算|分析|名词解释|阅读|完形|主观|客观)"
    )
    // 无题号独立题型头：当 OCR 漏识了 "13." 只识别出 "[多选题]" / "【单选题】" 时仍能精准切题
    private val standaloneTypeHeaderRegex = Regex(
        "^[\\[【(（「〔|Il]?\\s*(单选题|多选题|判断题|填空题|简答题|论述题|计算题|分析题|名词解释|主观题|客观题)\\s*[\\]】)）」〕|]?$"
    )
    // 普通数字题号头：排除 5.11 章节测验二 等小数点章节号
    private val generalHeaderRegex = Regex("^(\\d{1,3})\\s*[.。、．]\\s*(?!\\d)([^\\s].{2,})")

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

    private data class VisualBadge(
        val centerX: Float,
        val centerY: Float,
        val top: Int,
        val bottom: Int,
        val isSelected: Boolean
    )

    private data class ExtractedOptions(
        val points: LinkedHashMap<String, PointF>,
        val texts: LinkedHashMap<String, String>,
        val selected: LinkedHashSet<String>,
        val inputFallbacks: MutableList<PointF>,
        val recoveredDisplayLines: List<String>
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
                if (t == "写笔记" || t == "写 笔记") continue
                if (t.length <= 24 && (t.contains("章节测验") || t.contains("随堂测验") || t.contains("单元测试"))) continue

                val elems = line.elements.mapNotNull { el ->
                    val eb = el.boundingBox ?: return@mapNotNull null
                    val et = normalizeCircledLetters(el.text.trim())
                    if (et.isBlank()) null else OcrElement(et, eb)
                }
                val firstElemBox = elems.firstOrNull()?.rect ?: box
                rawLines.add(OcrLine(t, box, firstElemBox, elems))
            }
        }

        // 预先在整屏左侧选项徽章列扫描一遍所有圆形/圆角方形选项徽章（耗时仅 ~3ms）
        val allVisualBadges = detectAllVisualBadges(bitmap, topCutoff, bottomCutoff)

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
        val flatExtracted = extractOptionsAndInputs(bitmap, contentRows, width, allVisualBadges)
        val blocks = buildQuestionBlocks(bitmap, contentRows, width, height, allVisualBadges)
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

    /**
     * 像素级扫描左侧选项徽章列（x ∈ [0.03W, 0.16W]）：
     * 同时识别单选题圆形与多选题圆角方形徽章（实心选中 & 空心未选），
     * 彻底解决 ML Kit 中文 OCR 漏识圆角方框内单字母 A/B/C/D 导致多选题被跳过的问题。
     */
    private fun detectAllVisualBadges(bitmap: Bitmap, yStart: Int, yEnd: Int): List<VisualBadge> {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (w * 0.030f).toInt().coerceIn(0, w - 1)
        val x1 = (w * 0.160f).toInt().coerceIn(x0 + 1, w - 1)
        val y0 = yStart.coerceIn(0, h - 1)
        val y1 = yEnd.coerceIn(y0 + 1, h - 1)
        val xStep = if (w >= 900) 2 else 1

        val maxGap = maxOf(3, (w * 0.014f).toInt())
        val bands = mutableListOf<Pair<Int, Int>>()
        var curStart = -1
        var curEnd = -1

        for (y in y0..y1) {
            var blueCnt = 0
            var x = x0
            while (x <= x1) {
                if (isBadgeTintPixel(bitmap.getPixel(x, y))) {
                    blueCnt++
                }
                x += xStep
            }
            if (blueCnt >= 2) {
                if (curStart == -1) {
                    curStart = y
                    curEnd = y
                } else if (y - curEnd <= maxGap) {
                    curEnd = y
                } else {
                    bands.add(curStart to curEnd)
                    curStart = y
                    curEnd = y
                }
            }
        }
        if (curStart != -1) {
            bands.add(curStart to curEnd)
        }

        val minSize = (w * 0.048f).toInt()
        val maxSize = (w * 0.135f).toInt()
        val rInner = w * 0.019f
        val rOuter = w * 0.034f
        val result = mutableListOf<VisualBadge>()

        for ((by0, by1) in bands) {
            val bh = by1 - by0 + 1
            if (bh !in minSize..maxSize) continue

            var minX = w
            var maxX = -1
            var y = by0
            while (y <= by1) {
                var x = x0
                while (x <= x1) {
                    if (isBadgeTintPixel(bitmap.getPixel(x, y))) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                    }
                    x += xStep
                }
                y += 2
            }
            if (maxX <= minX) continue
            val bw = maxX - minX + 1
            if (bw !in minSize..maxSize) continue
            val aspect = bw.toFloat() / bh.toFloat()
            if (aspect !in 0.65f..1.45f) continue

            val cx = (minX + maxX) / 2f
            val cy = (by0 + by1) / 2f
            val selected = isSolidAccentBadgeAt(bitmap, cx, cy, rInner, rOuter)
            result.add(VisualBadge(cx, cy, by0, by1, selected))
        }
        return result
    }

    /**
     * 判断像素是否为学习通选项徽章色（蓝色实心、蓝色边框、或浅灰蓝边框），
     * 精确排除纯白背景与中性灰/黑色文字（r≈g≈b）。
     */
    private fun isBadgeTintPixel(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return (b - r >= 10) && (b >= g) && (r < 236)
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

    private fun matchQuestionHeader(text: String): Pair<Boolean, String?> {
        val t = text.trim()
        if (t.contains("章节测验") || t.contains("随堂测验") || t.contains("单元测试")) {
            return false to null
        }
        val strongMatch = strongHeaderRegex.find(t)
        if (strongMatch != null) {
            val numStr = strongMatch.groupValues[1]
                .replace('I', '1')
                .replace('l', '1')
                .replace('|', '1')
            val digits = numStr.filter { it.isDigit() }.takeIf { it.isNotEmpty() }
            return true to digits
        }
        if (standaloneTypeHeaderRegex.matches(t)) {
            return true to null
        }
        val generalMatch = generalHeaderRegex.find(t)
        if (generalMatch != null) {
            return true to generalMatch.groupValues[1]
        }
        return false to null
    }

    /**
     * 选项序列重置二次切分器：
     * 即使某道题的题号头被 OCR 完全漏识，只要在同一个区块内出现「已见 B/C/D 选项 -> 出现题干文字 -> 又出现选项 A（或左列徽章重启）」，
     * 自动在上一题最后一个选项之后切开，绝不把上一题已选的 C/D 与下一题未选的 A/B/C/D 混为一题。
     */
    private fun splitByOptionCycleReset(
        raw: RawBlock,
        screenWidth: Int,
        allVisualBadges: List<VisualBadge>
    ): List<RawBlock> {
        val rows = raw.rows
        if (rows.size < 4) return listOf(raw)

        val result = mutableListOf<RawBlock>()
        var currentRows = mutableListOf<VisualRow>()
        var currentNum = raw.questionNumber
        var lastOptionRowIdxInCurrent = -1
        var sawLaterOption = false
        var optionCountInCurrent = 0
        var sawStemAfterOptions = false

        for (row in rows) {
            val t = row.text.trim()
            val optMatch = optionRegex.find(t)
            val isOcrOpt = optMatch != null && row.firstLine.rect.left < screenWidth * 0.35f
            val optLetter = if (isOcrOpt) optMatch!!.groupValues[1].uppercase() else null
            val hasAlignedBadge = allVisualBadges.any { abs(it.centerY - row.centerY) <= screenWidth * 0.05f }
            val isOptionLike = isOcrOpt || hasAlignedBadge

            val shouldSplitByLetterA = sawLaterOption && optLetter == "A"
            val shouldSplitByVisualReset = optionCountInCurrent >= 2 && sawStemAfterOptions && isOptionLike

            if ((shouldSplitByLetterA || shouldSplitByVisualReset) && lastOptionRowIdxInCurrent >= 0) {
                val splitAt = lastOptionRowIdxInCurrent + 1
                if (splitAt < currentRows.size) {
                    val finished = currentRows.subList(0, splitAt).toMutableList()
                    val carriedStem = currentRows.subList(splitAt, currentRows.size).toMutableList()
                    result.add(RawBlock(currentNum, finished))
                    currentRows = carriedStem
                    currentNum = null
                    lastOptionRowIdxInCurrent = -1
                    sawLaterOption = false
                    optionCountInCurrent = 0
                    sawStemAfterOptions = false
                }
            }

            // 检测在选项之后出现的左对齐独立新题干（与上一选项间距 > 0.075W，排除选项多行换行）
            if (!isOptionLike && lastOptionRowIdxInCurrent >= 0) {
                val prevOptBottom = currentRows[lastOptionRowIdxInCurrent].bottom
                val isLeftMarginStem = row.firstLine.rect.left < screenWidth * 0.14f &&
                    (row.top - prevOptBottom) > screenWidth * 0.075f
                if (isLeftMarginStem) {
                    sawStemAfterOptions = true
                }
            }

            currentRows.add(row)
            if (isOptionLike) {
                lastOptionRowIdxInCurrent = currentRows.lastIndex
                optionCountInCurrent++
                if (optLetter != null && optLetter != "A") {
                    sawLaterOption = true
                }
            }
        }

        if (currentRows.isNotEmpty()) {
            result.add(RawBlock(currentNum, currentRows))
        }
        return if (result.isEmpty()) listOf(raw) else result
    }

    private fun buildQuestionBlocks(
        bitmap: Bitmap,
        rows: List<VisualRow>,
        width: Int,
        height: Int,
        allVisualBadges: List<VisualBadge>
    ): List<QuestionBlock> {
        if (rows.isEmpty()) return emptyList()

        val rawBlocks = mutableListOf<RawBlock>()
        val preamble = mutableListOf<VisualRow>()

        for (row in rows) {
            val (isHeader, qNum) = matchQuestionHeader(row.text)
            if (isHeader) {
                rawBlocks.add(RawBlock(qNum, mutableListOf(row)))
            } else {
                if (rawBlocks.isEmpty()) {
                    preamble.add(row)
                } else {
                    rawBlocks.last().rows.add(row)
                }
            }
        }

        val candidateBlocks = mutableListOf<RawBlock>()

        if (rawBlocks.isEmpty()) {
            // 整屏未匹配到题号头时，先用选项序列重置切分器拆开可能粘在一起的两道题
            val split = splitByOptionCycleReset(RawBlock(null, preamble), width, allVisualBadges)
            candidateBlocks.addAll(split)
        } else {
            if (preamble.isNotEmpty()) {
                val splitPre = splitByOptionCycleReset(RawBlock(null, preamble), width, allVisualBadges)
                for (preBlock in splitPre) {
                    val preBadges = badgesForRows(preBlock.rows, allVisualBadges, width)
                    val preExt = extractOptionsAndInputs(bitmap, preBlock.rows, width, preBadges)
                    val preStem = buildStemSignature(preBlock.rows, width, preBadges)
                    val ocrAnchoredA = preBlock.rows.any { r ->
                        val m = optionRegex.find(r.text.trim())
                        m != null && m.groupValues[1].uppercase() == "A" && r.firstLine.rect.left < width * 0.35f
                    }
                    val hasFullHeadOptions = ((preExt.points.containsKey("A") && preExt.points.containsKey("B")) &&
                        (ocrAnchoredA || preBadges.size >= 3)) ||
                        (preExt.points.containsKey("正确") && preExt.points.containsKey("错误"))
                    val hasTextArea = preExt.inputFallbacks.isNotEmpty() && preStem.length >= 10
                    if ((hasFullHeadOptions && preStem.length >= 8) || hasTextArea) {
                        candidateBlocks.add(preBlock)
                    }
                }
            }
            for (rb in rawBlocks) {
                candidateBlocks.addAll(splitByOptionCycleReset(rb, width, allVisualBadges))
            }
        }

        return candidateBlocks.mapIndexed { idx, raw ->
            val blockBadges = badgesForRows(raw.rows, allVisualBadges, width)
            val ext = extractOptionsAndInputs(bitmap, raw.rows, width, blockBadges)

            // 若通过视觉徽章补全了 OCR 漏识的选项字母，将带字母的完整选项文本拼给模型，确保模型准确返回 A/B/C/D
            val baseText = raw.rows.joinToString("\n") { it.text }
            val blockText = if (ext.recoveredDisplayLines.isNotEmpty()) {
                "$baseText\n[识别补全选项]\n${ext.recoveredDisplayLines.joinToString("\n")}"
            } else {
                baseText
            }

            val typeHint = detectTypeHint(blockText)
            val topY = raw.rows.first().top
            val bottomY = maxOf(raw.rows.last().bottom, blockBadges.maxOfOrNull { it.bottom.toFloat() } ?: 0f)
            val isLast = idx == candidateBlocks.lastIndex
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
                stemSignature = buildStemSignature(raw.rows, width, blockBadges),
                optionASignature = extractOptionASignature(raw.rows, width, ext.texts),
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

    private fun badgesForRows(
        rows: List<VisualRow>,
        allVisualBadges: List<VisualBadge>,
        screenWidth: Int
    ): List<VisualBadge> {
        if (rows.isEmpty() || allVisualBadges.isEmpty()) return emptyList()
        val pad = screenWidth * 0.045f
        val minY = rows.first().top - pad
        val maxY = rows.last().bottom + pad
        return allVisualBadges.filter { it.centerY in minY..maxY }
    }

    private fun extractOptionsAndInputs(
        bitmap: Bitmap,
        rows: List<VisualRow>,
        screenWidth: Int,
        blockVisualBadges: List<VisualBadge>
    ): ExtractedOptions {
        val optionPoints = linkedMapOf<String, PointF>()
        val optionTexts = linkedMapOf<String, String>()
        val selectedOptions = linkedSetOf<String>()
        val inputFallbackPoints = mutableListOf<PointF>()
        val letterRowIndex = mutableMapOf<String, Int>()
        val matchedRows = mutableSetOf<Int>()
        val recoveredLines = mutableListOf<String>()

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

                val matchedBadge = blockVisualBadges.minByOrNull { abs(it.centerY - badgeBox.exactCenterY()) }
                    ?.takeIf { abs(it.centerY - badgeBox.exactCenterY()) <= screenWidth * 0.055f }

                val selected = matchedBadge?.isSelected
                    ?: isBadgeFilledWithAccent(bitmap, badgeBox, screenWidth, checkLeftRadio = false)

                // 关键修复：覆盖同字母选项时同步清除旧选中态，杜绝上一题残余选中态污染下一题！
                if (selected) {
                    selectedOptions.add(letter)
                } else {
                    selectedOptions.remove(letter)
                }

                if (isTrueText(body)) {
                    optionPoints["正确"] = safeTapPoint
                    optionPoints["对"] = safeTapPoint
                    if (selected) selectedOptions.add("正确") else selectedOptions.remove("正确")
                } else if (isFalseText(body)) {
                    optionPoints["错误"] = safeTapPoint
                    optionPoints["错"] = safeTapPoint
                    if (selected) selectedOptions.add("错误") else selectedOptions.remove("错误")
                }
            } else {
                when {
                    isTrueText(t) -> {
                        optionPoints["正确"] = safeTapPoint
                        optionPoints["对"] = safeTapPoint
                        matchedRows.add(rowIdx)
                        val sel = isBadgeFilledWithAccent(bitmap, badgeBox, screenWidth, checkLeftRadio = true)
                        if (sel) selectedOptions.add("正确") else selectedOptions.remove("正确")
                    }
                    isFalseText(t) -> {
                        optionPoints["错误"] = safeTapPoint
                        optionPoints["错"] = safeTapPoint
                        matchedRows.add(rowIdx)
                        val sel = isBadgeFilledWithAccent(bitmap, badgeBox, screenWidth, checkLeftRadio = true)
                        if (sel) selectedOptions.add("错误") else selectedOptions.remove("错误")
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

        // 视觉徽章补全引擎：当 ML Kit 漏识多选题圆角方框内的字母 A/B/C/D 时，用像素检测到的徽章精准补全坐标与文字！
        val orderedLetters = listOf("A", "B", "C", "D", "E", "F", "G", "H")
        if (blockVisualBadges.isNotEmpty()) {
            val sortedBadges = blockVisualBadges.sortedBy { it.centerY }
            val yTol = screenWidth * 0.055f

            // 建立「已知视觉徽章索引 -> OCR 已识字母」的锚点表
            val badgeToLetter = mutableMapOf<Int, String>()
            for ((bIdx, badge) in sortedBadges.withIndex()) {
                val matchedLetter = optionPoints.entries
                    .filter { it.key in orderedLetters }
                    .minByOrNull { abs(it.value.y - badge.centerY) }
                    ?.takeIf { abs(it.value.y - badge.centerY) <= yTol }
                    ?.key
                if (matchedLetter != null && matchedLetter !in badgeToLetter.values) {
                    badgeToLetter[bIdx] = matchedLetter
                    // 用像素精准徽章中心微调点击坐标，同时同步最准确的选中态
                    optionPoints[matchedLetter] = PointF(badge.centerX, badge.centerY)
                    if (badge.isSelected) selectedOptions.add(matchedLetter) else selectedOptions.remove(matchedLetter)
                }
            }

            // 为 OCR 漏识的徽章按序列推算准确字母（优先参考最近锚点偏移，全漏时从 A 顺排）
            if (badgeToLetter.size < sortedBadges.size) {
                val anchorEntry = badgeToLetter.entries.firstOrNull()
                val startOffset = if (anchorEntry != null) {
                    orderedLetters.indexOf(anchorEntry.value) - anchorEntry.key
                } else {
                    0
                }
                for ((bIdx, badge) in sortedBadges.withIndex()) {
                    if (badgeToLetter.containsKey(bIdx)) continue
                    val letterIdx = bIdx + startOffset
                    if (letterIdx !in orderedLetters.indices) continue
                    val letter = orderedLetters[letterIdx]
                    if (optionPoints.containsKey(letter)) continue

                    optionPoints[letter] = PointF(badge.centerX, badge.centerY)
                    if (badge.isSelected) selectedOptions.add(letter) else selectedOptions.remove(letter)

                    val textRow = rows.minByOrNull { abs(it.centerY - badge.centerY) }
                        ?.takeIf { abs(it.centerY - badge.centerY) <= yTol }
                    val cleanBody = textRow?.text?.trim().orEmpty()
                    if (cleanBody.isNotEmpty()) {
                        optionTexts[letter] = cleanBody
                        recoveredLines.add("$letter. $cleanBody")
                        if (isTrueText(cleanBody)) {
                            optionPoints["正确"] = PointF(badge.centerX, badge.centerY)
                            optionPoints["对"] = PointF(badge.centerX, badge.centerY)
                            if (badge.isSelected) selectedOptions.add("正确") else selectedOptions.remove("正确")
                        } else if (isFalseText(cleanBody)) {
                            optionPoints["错误"] = PointF(badge.centerX, badge.centerY)
                            optionPoints["错"] = PointF(badge.centerX, badge.centerY)
                            if (badge.isSelected) selectedOptions.add("错误") else selectedOptions.remove("错误")
                        }
                    }
                }
            }
        }

        // 二级几何插值兜底（适配极少数非蓝色主题皮肤导致视觉徽章未命中的情况）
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
                    val body = candidateRow.value.text.trim()
                    optionTexts[missingLetter] = body
                    recoveredLines.add("$missingLetter. $body")
                }
                if (isSolidAccentBadgeAt(bitmap, avgBadgeX, inferredY, screenWidth * 0.019f, screenWidth * 0.034f)) {
                    selectedOptions.add(missingLetter)
                }
            }
        }

        return ExtractedOptions(optionPoints, optionTexts, selectedOptions, inputFallbackPoints, recoveredLines)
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

    private fun buildStemSignature(
        rows: List<VisualRow>,
        screenWidth: Int,
        blockVisualBadges: List<VisualBadge>
    ): String {
        val headerPrefixRegex = Regex(
            "^([0-9Il|]{1,3})?\\s*[.。、,，．:：]?\\s*[\\[【(（「〔|Il]?\\s*(?:单选|多选|判断|填空|简答|论述|计算|分析|名词解释|阅读|完形|主观|客观)[题]?\\s*[\\]】)）」〕|]?"
        )
        val firstBadgeY = blockVisualBadges.minOfOrNull { it.top.toFloat() }
        val stemLines = mutableListOf<String>()
        for (row in rows) {
            val t = row.text.trim()
            if (optionRegex.containsMatchIn(t) && row.firstLine.rect.left < screenWidth * 0.35f) {
                break
            }
            if (firstBadgeY != null && row.centerY >= firstBadgeY - screenWidth * 0.015f) {
                break
            }
            stemLines.add(t)
        }
        val stripped = stemLines.joinToString("")
            .replaceFirst(headerPrefixRegex, "")
            .replace(Regex("[\\s\\p{Punct}，。？！；：（）【】《》、]"), "")
        return stripped.take(48)
    }

    private fun extractOptionASignature(
        rows: List<VisualRow>,
        screenWidth: Int,
        optionTexts: Map<String, String>
    ): String {
        optionTexts["A"]?.let { body ->
            val clean = body.replace(Regex("[\\s\\p{Punct}，。？！；：（）【】《》、]"), "")
            if (clean.isNotEmpty()) return clean.take(16)
        }
        val optARegex = Regex("^[(（\\[【|「〔]?\\s*[Aa](?:[.、,，:：)）\\]】|」〕\\s]+|$|(?=[\\u4E00-\\u9FFF0-9《（【“‘\\-+]))")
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
        text.contains("简答") || text.contains("论述") || text.contains("计算题") ||
            text.contains("分析题") || text.contains("名词解释") || text.contains("主观题") ||
            text.contains("问答") || text.contains("辨析") || text.contains("案例分析") ||
            text.contains("材料分析") || text.contains("应用题") || text.contains("证明题") -> "简答题"
        text.contains("单选") -> "单选题"
        else -> "未知题型（请自行判断）"
    }
}
