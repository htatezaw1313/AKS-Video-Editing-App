package com.aks.videoeditor

import android.content.Context
import android.graphics.*
import android.os.Build
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import org.json.JSONArray
import org.json.JSONObject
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
    val stroke: Float,
    val lineHeight: Float,
    val letterSpace: Float,
    val color: String,
    val bg: Boolean,
    val fixedBottom: Boolean,
    val max2Lines: Boolean,
    val fontMode: String,
    val rot: Float
)

data class VisualOverlayItem(
    val id: String,
    val kind: String, // "logo" or "blur"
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

    private val customTypeface: Typeface? = try {
        if (!customFontPath.isNullOrEmpty() && File(customFontPath).exists()) {
            Typeface.createFromFile(File(customFontPath))
        } else null
    } catch (_: Exception) { null }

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
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        // Convert output timeline time back to source timeline seconds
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

        // Swap double-buffer so Media3 BitmapOverlay detects a new Bitmap ref & uploads texture cleanly
        val nextBmp = if (currentBmp === bmpA) bmpB else bmpA
        val canvas = if (nextBmp === bmpA) canvasA else canvasB
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val refScale = outH / 720f

        // 1. Draw Blur Boxes & PNG Logos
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
                // Multi-layer frosted cover box to mask Chinese subtitles cleanly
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
                    // Default AKS Badge
                    val rect = RectF(-bw / 2f, -bh / 2f, bw / 2f, bh / 2f)
                    boxPaint.style = Paint.Style.FILL
                    boxPaint.color = Color.argb((v.opacity * 215f).roundToInt().coerceIn(0, 255), 14, 16, 22)
                    canvas.drawRoundRect(rect, 12f * refScale, 12f * refScale, boxPaint)
                    boxPaint.style = Paint.Style.STROKE
                    boxPaint.strokeWidth = 3f * refScale
                    boxPaint.color = Color.parseColor("#FFFF00")
                    canvas.drawRoundRect(rect, 12f * refScale, 12f * refScale, boxPaint)
                    fillPaint.typeface = Typeface.DEFAULT_BOLD
                    fillPaint.textSize = bh * 0.56f
                    fillPaint.color = Color.parseColor("#FFFF00")
                    val fm = fillPaint.fontMetrics
                    val textY = -(fm.ascent + fm.descent) / 2f
                    canvas.drawText("AKS", 0f, textY, fillPaint)
                }
            }
            canvas.restore()
        }

        // 2. Draw SRT Subtitles & Custom Texts (Exact WYSIWYG Parity)
        for (t in activeTexts) {
            if (t.text.isBlank()) continue
            drawTextItem(canvas, t, refScale)
        }

        currentBmp = nextBmp
        return currentBmp
    }

    private fun resolveTypeface(fontMode: String, weight: Int): Typeface {
        val base = when {
            fontMode == "custom" && customTypeface != null -> customTypeface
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

        val tf = resolveTypeface(t.fontMode, t.weight)
        fillPaint.typeface = tf; fillPaint.isFakeBoldText = t.weight >= 700
        fillPaint.textSize = fontSizePx
        fillPaint.letterSpacing = (t.letterSpace / max(1f, t.size)) * 0.6f
        fillPaint.color = try { Color.parseColor(t.color) } catch (_: Exception) { Color.parseColor("#FFFF00") }

        strokePaint.typeface = tf; strokePaint.isFakeBoldText = t.weight >= 700
        strokePaint.textSize = fontSizePx
        strokePaint.letterSpacing = fillPaint.letterSpacing
        strokePaint.color = Color.BLACK
        strokePaint.strokeWidth = strokePx * 1.65f; strokePaint.setShadowLayer(4f * refScale, 0f, 2f * refScale, Color.argb(215, 0, 0, 0))

        val lines = wrapTextMyanmarSafe(t.text, fillPaint, maxBoxW, if (t.max2Lines) 2 else 0)
        if (lines.isEmpty()) return

        val maxLineW = lines.maxOfOrNull { fillPaint.measureText(it) } ?: 0f
        val totalH = lines.size * lineHeightPx

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(t.rot)

        // Anchor calculation:
        // Fixed Bottom Anchor => bottom line stays locked at y=0, upper lines stack upward!
        val fm = fillPaint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f

        val topY = if (t.fixedBottom) -totalH else -totalH / 2f

        if (t.bg) {
            val padX = 18f * refScale
            val padY = 10f * refScale
            val rect = RectF(
                -maxLineW / 2f - padX,
                topY - padY,
                maxLineW / 2f + padX,
                topY + totalH + padY
            )
            boxPaint.style = Paint.Style.FILL
            boxPaint.color = Color.argb(185, 0, 0, 0)
            canvas.drawRoundRect(rect, 10f * refScale, 10f * refScale, boxPaint)
        }

        for (i in lines.indices) {
            val lineCenterY = topY + (i + 0.5f) * lineHeightPx
            val baselineY = lineCenterY + baselineOffset
            val lineStr = lines[i]

            if (strokePx > 0.5f) {
                canvas.drawText(lineStr, 0f, baselineY, strokePaint)
            }
            canvas.drawText(lineStr, 0f, baselineY, fillPaint)
        }

        canvas.restore()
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
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()

        val rawParas = clean.split("\n")
        val lines = ArrayList<String>()

        for (para in rawParas) {
            val p = para.trim()
            if (p.isEmpty()) continue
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
                        // Wrap long Myanmar word by ICU grapheme clusters (never splits stacks/vowels)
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

        if (maxLines == 2 && lines.size > 2) {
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
                        weight = o.optInt("weight", 800),
                        stroke = o.optDouble("stroke", 12.0).toFloat(),
                        lineHeight = o.optDouble("lh", 1.38).toFloat(),
                        letterSpace = o.optDouble("ls", 0.0).toFloat(),
                        color = o.optString("color", "#FFFF00"),
                        bg = o.optBoolean("bg", false),
                        fixedBottom = o.optBoolean("fixedBottom", true),
                        max2Lines = o.optBoolean("max2Lines", true),
                        fontMode = o.optString("font", "system"),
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
