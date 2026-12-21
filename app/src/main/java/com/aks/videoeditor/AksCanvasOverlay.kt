package com.aks.videoeditor

import android.content.Context
import android.graphics.*
import android.os.Build
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import org.json.JSONArray
import java.io.File
import java.text.BreakIterator
import kotlin.math.max
import kotlin.math.roundToInt

data class TextOverlayItem(
    val id: String,
    val text: String,
    val startSec: Double,
    val endSec: Double,
    val x: Float,
    val y: Float,
    val w: Float,
    val size: Float,
    val weight: Int,
    val bold: Float,
    val stroke: Float,
    val lineHeight: Float,
    val letterSpace: Float,
    val color: String,
    val bg: Boolean,
    val fixedBottom: Boolean,
    val max2Lines: Boolean,
    val fontMode: String,
    val fontPath: String,
    val effect: String,
    val rot: Float
)

data class VisualOverlayItem(
    val id: String,
    val kind: String,
    val startSec: Double,
    val endSec: Double,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val opacity: Float,
    val rot: Float,
    val blurPx: Float,
    val logoBitmap: Bitmap?
)

@OptIn(UnstableApi::class)
class AksCanvasOverlay(
    private val context: Context,
    private val outW: Int,
    private val outH: Int,
    private val exportStartSec: Double,
    private val speedFactor: Double,
    private val textItems: List<TextOverlayItem>,
    private val visualItems: List<VisualOverlayItem>,
    customFontPath: String?
) : BitmapOverlay() {

    private val bmpA: Bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    private val bmpB: Bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    private var currentBmp: Bitmap = bmpA
    private var lastRenderKey: String = "__INIT__"
    private val canvasA = Canvas(bmpA)
    private val canvasB = Canvas(bmpB)

    private val typefaceCache = HashMap<String, Typeface?>()
    private val defaultCustomTypeface: Typeface? = loadTypefaceFromPath(customFontPath)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
        textAlign = Paint.Align.CENTER
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
        textAlign = Paint.Align.CENTER
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
        textAlign = Paint.Align.CENTER
        style = Paint.Style.FILL
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun loadTypefaceFromPath(path: String?): Typeface? {
        if (path.isNullOrEmpty()) return null
        if (typefaceCache.containsKey(path)) return typefaceCache[path]
        val tf = try {
            val f = File(path)
            if (f.exists()) Typeface.createFromFile(f) else null
        } catch (_: Exception) { null }
        typefaceCache[path] = tf
        return tf
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val outSec = presentationTimeUs / 1_000_000.0
        val timelineSec = exportStartSec + (outSec * speedFactor)

        val activeVisuals = visualItems.filter { timelineSec >= it.startSec && timelineSec <= it.endSec }
        val activeTexts = textItems.filter { timelineSec >= it.startSec && timelineSec <= it.endSec }

        val keyBuilder = StringBuilder()
        for (v in activeVisuals) keyBuilder.append('V').append(v.id).append('|')
        for (t in activeTexts) keyBuilder.append('T').append(t.id).append('|')
        val key = keyBuilder.toString()

        if (key == lastRenderKey) {
            return currentBmp
        }
        lastRenderKey = key

        val nextBmp = if (currentBmp === bmpA) bmpB else bmpA
        val canvas = if (nextBmp === bmpA) canvasA else canvasB
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val refScale = outH / 720f

        for (v in activeVisuals) {
            val cx = (v.x / 100f) * outW
            val cy = (v.y / 100f) * outH
            val bw = (v.w / 100f) * outW
            val bh = (v.h / 100f) * outH

            canvas.save()
            canvas.translate(cx, cy)
            canvas.rotate(v.rot)

            if (v.kind == "blur") {
                val rect = RectF(-bw / 2f, -bh / 2f, bw / 2f, bh / 2f)
                boxPaint.style = Paint.Style.FILL
                boxPaint.color = Color.argb((v.opacity * 230f).roundToInt().coerceIn(0, 255), 14, 16, 22)
                canvas.drawRoundRect(rect, 10f * refScale, 10f * refScale, boxPaint)
            } else if (v.kind == "logo") {
                if (v.logoBitmap != null && !v.logoBitmap.isRecycled) {
                    val dst = RectF(-bw / 2f, -bh / 2f, bw / 2f, bh / 2f)
                    boxPaint.alpha = (v.opacity * 255f).roundToInt().coerceIn(0, 255)
                    boxPaint.isFilterBitmap = true
                    canvas.drawBitmap(v.logoBitmap, null, dst, boxPaint)
                    boxPaint.alpha = 255
                } else {
                    val rect = RectF(-bw / 2f, -bh / 2f, bw / 2f, bh / 2f)
                    boxPaint.style = Paint.Style.FILL
                    boxPaint.color = Color.argb((v.opacity * 215f).roundToInt().coerceIn(0, 255), 14, 16, 22)
                    canvas.drawRoundRect(rect, 12f * refScale, 12f * refScale, boxPaint)
                    boxPaint.style = Paint.Style.STROKE
                    boxPaint.strokeWidth = 3f * refScale
                    boxPaint.color = Color.parseColor("#FFFF00")
                    canvas.drawRoundRect(rect, 12f * refScale, 12f * refScale, boxPaint)
                    fillPaint.clearShadowLayer()
                    fillPaint.style = Paint.Style.FILL
                    fillPaint.typeface = Typeface.DEFAULT_BOLD
                    fillPaint.isFakeBoldText = true
                    fillPaint.textSize = bh * 0.56f
                    fillPaint.color = Color.parseColor("#FFFF00")
                    val fm = fillPaint.fontMetrics
                    val textY = -(fm.ascent + fm.descent) / 2f
                    canvas.drawText("AKS", 0f, textY, fillPaint)
                }
            }
            canvas.restore()
        }

        for (t in activeTexts) {
            if (t.text.isBlank()) continue
            drawTextItem(canvas, t, refScale)
        }

        currentBmp = nextBmp
        return currentBmp
    }

    private fun resolveTypeface(fontMode: String, fontPath: String, weight: Int): Typeface {
        val customTf = loadTypefaceFromPath(fontPath) ?: defaultCustomTypeface
        val base = when {
            fontMode == "custom" && customTf != null -> customTf
            fontMode == "serif" -> Typeface.SERIF
            else -> Typeface.SANS_SERIF
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(base, weight.coerceIn(100, 900), false)
        } else {
            if (weight >= 650) Typeface.create(base, Typeface.BOLD) else base
        }
    }

    private fun drawTextItem(canvas: Canvas, t: TextOverlayItem, refScale: Float) {
        val cx = (t.x / 100f) * outW
        val cy = (t.y / 100f) * outH
        val maxBoxW = max(80f, (t.w / 100f) * outW)
        val fontSizePx = max(10f, t.size * refScale)
        val strokePx = max(0f, t.stroke * refScale)
        val lineHeightPx = fontSizePx * t.lineHeight
        val boldPx = max(0f, t.bold * refScale)

        val tf = resolveTypeface(t.fontMode, t.fontPath, 500)
        val letterSp = (t.letterSpace / max(1f, t.size)) * 0.6f

        // Resolve CapCut-style Font Effect palette
        val userColor = try { Color.parseColor(t.color) } catch (_: Exception) { Color.parseColor("#FFFF00") }
        var fillColor = userColor
        var outlineColor = Color.BLACK
        var glowColor = 0
        var glowRadius = 0f
        var tapeBgColor = 0
        var glitch3d = false
        var redLightning = false
        var forceStroke = false

        when (t.effect) {
            "yellow_glow" -> {
                fillColor = Color.parseColor("#FFE600")
                outlineColor = Color.BLACK
                glowColor = Color.parseColor("#FFB800")
                glowRadius = 18f * refScale
                forceStroke = true
            }
            "red_lightning" -> {
                fillColor = Color.WHITE
                outlineColor = Color.parseColor("#0A0A0A")
                glowColor = Color.BLACK
                glowRadius = 16f * refScale
                redLightning = true
                forceStroke = true
            }
            "red_neon" -> {
                fillColor = Color.WHITE
                outlineColor = Color.parseColor("#E60023")
                glowColor = Color.parseColor("#FF0022")
                glowRadius = 22f * refScale
                forceStroke = true
            }
            "cyan_neon" -> {
                fillColor = Color.WHITE
                outlineColor = Color.parseColor("#00A8FF")
                glowColor = Color.parseColor("#00E5FF")
                glowRadius = 22f * refScale
                forceStroke = true
            }
            "fire" -> {
                fillColor = Color.parseColor("#FF8C00")
                outlineColor = Color.parseColor("#6B0000")
                glowColor = Color.parseColor("#FF2A00")
                glowRadius = 20f * refScale
                forceStroke = true
            }
            "green_neon" -> {
                fillColor = Color.parseColor("#39FF7A")
                outlineColor = Color.parseColor("#003B16")
                glowColor = Color.parseColor("#00FF55")
                glowRadius = 18f * refScale
                forceStroke = true
            }
            "gold_3d" -> {
                fillColor = Color.parseColor("#FFD54F")
                outlineColor = Color.parseColor("#7A4900")
                glowColor = Color.parseColor("#FF9800")
                glowRadius = 14f * refScale
                forceStroke = true
            }
            "white_glow" -> {
                fillColor = Color.WHITE
                outlineColor = Color.parseColor("#2A2E39")
                glowColor = Color.WHITE
                glowRadius = 22f * refScale
            }
            "purple_neon" -> {
                fillColor = Color.WHITE
                outlineColor = Color.parseColor("#9D2BFF")
                glowColor = Color.parseColor("#D500F9")
                glowRadius = 24f * refScale
                forceStroke = true
            }
            "cyan_red_3d" -> {
                fillColor = Color.WHITE
                outlineColor = Color.BLACK
                glitch3d = true
            }
            "paper_tape" -> {
                fillColor = Color.parseColor("#181818")
                outlineColor = Color.TRANSPARENT
                tapeBgColor = Color.parseColor("#EADBC0")
            }
            "white_box" -> {
                fillColor = Color.parseColor("#111111")
                outlineColor = Color.TRANSPARENT
                tapeBgColor = Color.WHITE
            }
        }

        fillPaint.clearShadowLayer()
        fillPaint.typeface = tf
        fillPaint.isFakeBoldText = false
        fillPaint.textSize = fontSizePx
        fillPaint.letterSpacing = letterSp
        fillPaint.color = fillColor
        if (boldPx > 0.05f) {
            fillPaint.style = Paint.Style.FILL_AND_STROKE
            fillPaint.strokeWidth = boldPx
            fillPaint.strokeJoin = Paint.Join.ROUND
            fillPaint.strokeCap = Paint.Cap.ROUND
        } else {
            fillPaint.style = Paint.Style.FILL
            fillPaint.strokeWidth = 0f
        }

        strokePaint.clearShadowLayer()
        strokePaint.typeface = tf
        strokePaint.isFakeBoldText = false
        strokePaint.textSize = fontSizePx
        strokePaint.letterSpacing = letterSp
        strokePaint.color = outlineColor
        val effStroke = if (forceStroke) max(strokePx, 5f * refScale) else strokePx
        strokePaint.strokeWidth = (effStroke * 1.65f) + (boldPx * 1.1f)
        if (glowColor != 0 && glowRadius > 0f) {
            strokePaint.setShadowLayer(glowRadius, 0f, 0f, glowColor)
        } else {
            strokePaint.setShadowLayer(4f * refScale, 0f, 2f * refScale, Color.argb(215, 0, 0, 0))
        }

        val lines = wrapTextMyanmarSafe(t.text, fillPaint, maxBoxW, if (t.max2Lines) 2 else 0)
        if (lines.isEmpty()) return

        val maxLineW = lines.maxOfOrNull { if (it.isEmpty()) 0f else fillPaint.measureText(it) } ?: 0f
        val totalH = lines.size * lineHeightPx

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(t.rot)

        val fm = fillPaint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f
        val topY = if (t.fixedBottom) -totalH else -totalH / 2f

        if (t.bg || tapeBgColor != 0) {
            val padX = 18f * refScale
            val padY = 10f * refScale
            val rect = RectF(
                -maxLineW / 2f - padX,
                topY - padY,
                maxLineW / 2f + padX,
                topY + totalH + padY
            )
            boxPaint.style = Paint.Style.FILL
            boxPaint.color = if (tapeBgColor != 0) tapeBgColor else Color.argb(185, 0, 0, 0)
            canvas.drawRoundRect(rect, if (tapeBgColor != 0) 6f * refScale else 10f * refScale, if (tapeBgColor != 0) 6f * refScale else 10f * refScale, boxPaint)
        }

        for (i in lines.indices) {
            val lineStr = lines[i]
            if (lineStr.isEmpty()) continue
            val lineCenterY = topY + (i + 0.5f) * lineHeightPx
            val baselineY = lineCenterY + baselineOffset

            if (redLightning) {
                val lw = max(fontSizePx * 1.4f, fillPaint.measureText(lineStr))
                drawRedLightningBehind(canvas, lineCenterY, lw, fontSizePx, refScale, i * 131 + lineStr.length * 17)
            }

            if (glitch3d) {
                val shift = max(2.5f, fontSizePx * 0.065f)
                glowPaint.clearShadowLayer()
                glowPaint.typeface = tf
                glowPaint.textSize = fontSizePx
                glowPaint.letterSpacing = letterSp
                glowPaint.color = Color.parseColor("#00F2EA")
                canvas.drawText(lineStr, -shift, baselineY, glowPaint)
                glowPaint.color = Color.parseColor("#FF0050")
                canvas.drawText(lineStr, shift, baselineY, glowPaint)
                if (strokePx > 0.5f) {
                    strokePaint.strokeWidth = max(2f * refScale, strokePx * 0.7f)
                    canvas.drawText(lineStr, 0f, baselineY, strokePaint)
                }
                canvas.drawText(lineStr, 0f, baselineY, fillPaint)
                continue
            }

            if (glowColor != 0 && glowRadius > 0f) {
                glowPaint.typeface = tf
                glowPaint.textSize = fontSizePx
                glowPaint.letterSpacing = letterSp
                glowPaint.color = glowColor
                glowPaint.setShadowLayer(glowRadius, 0f, 0f, glowColor)
                canvas.drawText(lineStr, 0f, baselineY, glowPaint)
            }

            if (outlineColor != Color.TRANSPARENT && (effStroke > 0.5f)) {
                canvas.drawText(lineStr, 0f, baselineY, strokePaint)
            }
            canvas.drawText(lineStr, 0f, baselineY, fillPaint)
        }

        canvas.restore()
    }

    private fun drawRedLightningBehind(
        canvas: Canvas,
        centerY: Float,
        lineW: Float,
        fontSizePx: Float,
        refScale: Float,
        seedInit: Int
    ) {
        var seed = (seedInit * 1103515245 + 12345) and 0x7fffffff
        fun nextRand(): Float {
            seed = (seed * 1103515245 + 12345) and 0x7fffffff
            return (seed % 10000) / 10000f
        }

        // 1. Dark smoky shadow behind line
        boxPaint.clearShadowLayer()
        boxPaint.style = Paint.Style.FILL
        boxPaint.color = Color.argb(175, 0, 0, 0)
        boxPaint.setShadowLayer(18f * refScale, 0f, 0f, Color.argb(235, 0, 0, 0))
        val smokeRect = RectF(
            -lineW * 0.54f,
            centerY - fontSizePx * 0.56f,
            lineW * 0.54f,
            centerY + fontSizePx * 0.56f
        )
        canvas.drawRoundRect(smokeRect, fontSizePx * 0.4f, fontSizePx * 0.4f, boxPaint)
        boxPaint.clearShadowLayer()

        // 2. Jagged crimson-red lightning / crack veins behind text
        val boltCount = max(3, (lineW / max(1f, fontSizePx * 1.45f)).roundToInt()).coerceAtMost(9)
        val halfH = fontSizePx * 0.78f
        val redGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#FF1726")
            strokeWidth = max(1.8f, 2.3f * refScale)
            setShadowLayer(9f * refScale, 0f, 0f, Color.parseColor("#FF0018"))
        }
        val redCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#FF6B6B")
            strokeWidth = max(0.8f, 1.0f * refScale)
        }

        val span = lineW * 0.96f
        for (b in 0 until boltCount) {
            val baseX = -span / 2f + (if (boltCount == 1) span / 2f else (b.toFloat() / (boltCount - 1)) * span)
            var cx = baseX + (nextRand() - 0.5f) * fontSizePx * 0.35f
            var cy = centerY - halfH * (0.75f + nextRand() * 0.35f)
            val path = Path()
            path.moveTo(cx, cy)
            val segs = 5
            val stepY = (halfH * 1.85f) / segs
            for (s in 1..segs) {
                val nx = cx + (nextRand() - 0.5f) * fontSizePx * 0.55f
                val ny = cy + stepY * (0.75f + nextRand() * 0.45f)
                path.lineTo(nx, ny)
                // Occasional fork branch
                if (s == 2 || s == 3) {
                    val branchDir = if (nextRand() > 0.5f) 1f else -1f
                    val bx = nx + branchDir * fontSizePx * (0.28f + nextRand() * 0.35f)
                    val by = ny + (nextRand() - 0.3f) * fontSizePx * 0.45f
                    val fork = Path()
                    fork.moveTo(nx, ny)
                    fork.lineTo(bx, by)
                    canvas.drawPath(fork, redGlowPaint)
                    canvas.drawPath(fork, redCorePaint)
                }
                cx = nx
                cy = ny
            }
            canvas.drawPath(path, redGlowPaint)
            canvas.drawPath(path, redCorePaint)
        }
    }

    private fun segmentGraphemes(text: String): List<String> {
        val result = ArrayList<String>()
        val iter = BreakIterator.getCharacterInstance()
        iter.setText(text)
        var start = iter.first()
        var end = iter.next()
        while (end != BreakIterator.DONE) {
            result.add(text.substring(start, end))
            start = end
            end = iter.next()
        }
        return result
    }

    private fun wrapTextMyanmarSafe(text: String, paint: Paint, maxW: Float, maxLines: Int): List<String> {
        val clean = text.replace("\r", "").trim('\n', ' ', '\t')
        if (clean.isEmpty()) return emptyList()

        val hasManualEnter = clean.contains("\n")
        val rawParas = clean.split("\n")
        val lines = ArrayList<String>()

        for (para in rawParas) {
            val p = para.trim()
            // Preserve intentional blank lines created by pressing Enter twice!
            if (p.isEmpty()) {
                lines.add("")
                continue
            }
            if (paint.measureText(p) <= maxW) {
                lines.add(p)
                continue
            }
            val words = p.split(Regex("\\s+"))
            var cur = ""
            for (word in words) {
                val test = if (cur.isEmpty()) word else "$cur $word"
                if (paint.measureText(test) <= maxW) {
                    cur = test
                } else {
                    if (cur.isNotEmpty()) {
                        lines.add(cur)
                        cur = ""
                    }
                    if (paint.measureText(word) <= maxW) {
                        cur = word
                    } else {
                        val clusters = segmentGraphemes(word)
                        var part = ""
                        for (g in clusters) {
                            if (paint.measureText(part + g) <= maxW || part.isEmpty()) {
                                part += g
                            } else {
                                lines.add(part)
                                part = g
                            }
                        }
                        cur = part
                    }
                }
            }
            if (cur.isNotEmpty()) lines.add(cur)
        }

        // Only auto-cap at 2 lines when user did NOT manually press Enter
        if (!hasManualEnter && maxLines == 2 && lines.size > 2) {
            val joined = clean.replace(Regex("\\s+"), " ")
            val mid = joined.length / 2
            var splitIdx = -1
            var bestDist = Int.MAX_VALUE
            for (i in joined.indices) {
                if (joined[i] == ' ') {
                    val d = kotlin.math.abs(i - mid)
                    if (d < bestDist) {
                        bestDist = d
                        splitIdx = i
                    }
                }
            }
            if (splitIdx > 0) {
                return listOf(joined.substring(0, splitIdx).trim(), joined.substring(splitIdx + 1).trim())
            } else {
                val clusters = segmentGraphemes(joined)
                val half = max(1, clusters.size / 2)
                return listOf(
                    clusters.subList(0, half).joinToString(""),
                    clusters.subList(half, clusters.size).joinToString("")
                )
            }
        }
        return lines
    }

    override fun release() {
        super.release()
        try {
            if (!bmpA.isRecycled) bmpA.recycle()
            if (!bmpB.isRecycled) bmpB.recycle()
            for (v in visualItems) {
                v.logoBitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        } catch (_: Exception) {}
    }

    companion object {
        fun parseTextItems(arr: JSONArray?): List<TextOverlayItem> {
            val out = ArrayList<TextOverlayItem>()
            if (arr == null) return out
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    TextOverlayItem(
                        id = o.optString("id", "t$i"),
                        text = o.optString("text", ""),
                        startSec = o.optDouble("start", 0.0),
                        endSec = o.optDouble("end", 0.0),
                        x = o.optDouble("x", 50.0).toFloat(),
                        y = o.optDouble("y", 88.0).toFloat(),
                        w = o.optDouble("w", 86.0).toFloat(),
                        size = o.optDouble("size", 24.0).toFloat(),
                        weight = o.optInt("weight", 500),
                        bold = o.optDouble("bold", 0.8).toFloat().coerceIn(0f, 4f),
                        stroke = o.optDouble("stroke", 12.0).toFloat(),
                        lineHeight = o.optDouble("lh", 1.38).toFloat(),
                        letterSpace = o.optDouble("ls", 0.0).toFloat(),
                        color = o.optString("color", "#FFFF00"),
                        bg = o.optBoolean("bg", false),
                        fixedBottom = o.optBoolean("fixedBottom", true),
                        max2Lines = o.optBoolean("max2Lines", true),
                        fontMode = o.optString("font", "system"),
                        fontPath = o.optString("fontPath", ""),
                        effect = o.optString("effect", "none"),
                        rot = o.optDouble("rot", 0.0).toFloat()
                    )
                )
            }
            return out
        }

        fun parseVisualItems(arr: JSONArray?): List<VisualOverlayItem> {
            val out = ArrayList<VisualOverlayItem>()
            if (arr == null) return out
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val b64 = o.optString("srcBase64", "")
                var bmp: Bitmap? = null
                if (b64.isNotEmpty()) {
                    try {
                        val pure = if (b64.contains(",")) b64.substringAfter(",") else b64
                        val bytes = Base64.decode(pure, Base64.DEFAULT)
                        bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } catch (_: Exception) {}
                }
                out.add(
                    VisualOverlayItem(
                        id = o.optString("id", "v$i"),
                        kind = o.optString("kind", "logo"),
                        startSec = o.optDouble("start", 0.0),
                        endSec = o.optDouble("end", 0.0),
                        x = o.optDouble("x", 84.0).toFloat(),
                        y = o.optDouble("y", 10.0).toFloat(),
                        w = o.optDouble("w", 16.0).toFloat(),
                        h = o.optDouble("h", 9.0).toFloat(),
                        opacity = o.optDouble("opacity", 0.92).toFloat(),
                        rot = o.optDouble("rot", 0.0).toFloat(),
                        blurPx = o.optDouble("blurPx", 14.0).toFloat(),
                        logoBitmap = bmp
                    )
                )
            }
            return out
        }
    }
}
