package com.local.mediasharer

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Входная модель поста X (Twitter) для отрисовки на PNG-карточке.
 */
data class TweetRenderModel(
    val authorName: String,
    val authorHandle: String,
    val text: String,
    val dateLabel: String?,
    val avatarBitmap: Bitmap? = null,
    val replyingToHandle: String? = null,
    val parentTweet: TweetRenderModel? = null,
    val quoteTweet: TweetRenderModel? = null,
    val quoteThumbnail: Bitmap? = null,
    val mediaBadgeLabel: String? = null
)

/**
 * Итог генерации PNG-карточки твита.
 */
data class CardRenderResult(
    val file: File,
    val wasTruncated: Boolean
)

/**
 * Нативный генератор PNG-карточек твитов (включая контекст ответа и вложенную цитату)
 * на базе Canvas и StaticLayout с защитой от чрезмерной высоты изображения.
 */
object TweetCardRenderer {

    private const val CARD_WIDTH = 1080
    private const val MAX_CARD_HEIGHT = 3600
    private const val PADDING_H = 48f
    private const val PADDING_V = 44f
    private const val CONTENT_WIDTH = (CARD_WIDTH - PADDING_H * 2).toInt()

    private const val PARENT_AVATAR_SIZE = 84f
    private const val MAIN_AVATAR_SIZE = 96f
    private const val QUOTE_AVATAR_SIZE = 50f
    private const val QUOTE_PADDING = 28f
    private const val QUOTE_RADIUS = 24f
    private const val QUOTE_THUMB_MAX_HEIGHT = 360

    private val COLOR_BG = Color.parseColor("#15202B")
    private val COLOR_QUOTE_BG = Color.parseColor("#192734")
    private val COLOR_BORDER = Color.parseColor("#38444D")
    private val COLOR_TEXT_PRIMARY = Color.parseColor("#F7F9F9")
    private val COLOR_TEXT_PARENT = Color.parseColor("#D9E2EC")
    private val COLOR_TEXT_SECONDARY = Color.parseColor("#8B98A5")
    private val COLOR_ACCENT = Color.parseColor("#1D9BF0")

    private val AVATAR_FALLBACK_PALETTE = intArrayOf(
        Color.parseColor("#1D9BF0"),
        Color.parseColor("#7856FF"),
        Color.parseColor("#F91880"),
        Color.parseColor("#00BA7C"),
        Color.parseColor("#FF7A00")
    )

    private val HIGHLIGHT_REGEX = Regex("""(@[A-Za-z0-9_]{1,30}|#[\p{L}\p{N}_]+|https?://\S+)""")

    /**
     * Рассчитывает вёрстку, рисует карточку твита и сохраняет её в PNG-файл.
     */
    fun renderToFile(model: TweetRenderModel, outputFile: File): CardRenderResult {
        val mainTextPaint = createTextPaint(sizePx = 40f, color = COLOR_TEXT_PRIMARY)
        val parentTextPaint = createTextPaint(sizePx = 33f, color = COLOR_TEXT_PARENT)
        val quoteTextPaint = createTextPaint(sizePx = 33f, color = COLOR_TEXT_PRIMARY)
        val authorNamePaint = createTextPaint(sizePx = 36f, color = COLOR_TEXT_PRIMARY, bold = true)
        val authorHandlePaint = createTextPaint(sizePx = 30f, color = COLOR_TEXT_SECONDARY)
        val smallNamePaint = createTextPaint(sizePx = 31f, color = COLOR_TEXT_PRIMARY, bold = true)
        val smallHandlePaint = createTextPaint(sizePx = 27f, color = COLOR_TEXT_SECONDARY)
        val footerPaint = createTextPaint(sizePx = 27f, color = COLOR_TEXT_SECONDARY)
        val replyHintPaint = createTextPaint(sizePx = 29f, color = COLOR_TEXT_SECONDARY)

        val parentBlock = model.parentTweet?.let { parent ->
            val textWidth = (CONTENT_WIDTH - PARENT_AVATAR_SIZE - 24f).toInt().coerceAtLeast(200)
            val layout = buildStaticLayout(
                text = highlightEntities(parent.text.ifBlank { "[Медиа]" }),
                paint = parentTextPaint,
                width = textWidth,
                lineMultiplier = 1.24f,
                maxLines = 10
            )
            MeasuredParent(parent, layout)
        }

        val quoteBlock = model.quoteTweet?.let { quote ->
            val innerWidth = (CONTENT_WIDTH - QUOTE_PADDING * 2).toInt().coerceAtLeast(200)
            val qText = quote.text.ifBlank { "[Медиа в цитируемом посте]" }
            val layout = buildStaticLayout(
                text = highlightEntities(qText),
                paint = quoteTextPaint,
                width = innerWidth,
                lineMultiplier = 1.24f,
                maxLines = 12
            )
            val thumbHeight = calculateThumbnailHeight(model.quoteThumbnail, innerWidth)
            MeasuredQuote(quote, layout, model.quoteThumbnail, innerWidth, thumbHeight)
        }

        // Расчёт фиксированной высоты элементов вне основного текста для контроля лимита MAX_CARD_HEIGHT
        val parentSectionHeight = if (parentBlock != null) {
            val headerH = 44f
            val bodyH = parentBlock.textLayout.height.toFloat()
            max(PARENT_AVATAR_SIZE, headerH + 10f + bodyH) + 34f
        } else {
            0f
        }

        val replyHintHeight = if (parentBlock == null && !model.replyingToHandle.isNullOrBlank()) {
            46f
        } else {
            0f
        }

        val mainHeaderHeight = MAIN_AVATAR_SIZE + 26f
        val quoteSectionHeight = if (quoteBlock != null) {
            val thumbPart = if (quoteBlock.thumbHeight > 0) 20f + quoteBlock.thumbHeight else 0f
            26f + QUOTE_PADDING * 2 + QUOTE_AVATAR_SIZE + 16f + quoteBlock.textLayout.height + thumbPart
        } else {
            0f
        }
        val footerSectionHeight = 32f + 2f + 26f + 36f
        val fixedOverhead = PADDING_V * 2 + parentSectionHeight + replyHintHeight +
            mainHeaderHeight + quoteSectionHeight + footerSectionHeight

        val availableForMainText = (MAX_CARD_HEIGHT - fixedOverhead).toInt().coerceAtLeast(360)

        var wasTruncated = false
        val mainTextLayout: StaticLayout? = if (model.text.isNotBlank()) {
            val fullLayout = buildStaticLayout(
                text = highlightEntities(model.text),
                paint = mainTextPaint,
                width = CONTENT_WIDTH,
                lineMultiplier = 1.28f,
                maxLines = Int.MAX_VALUE
            )
            if (fullLayout.height <= availableForMainText) {
                fullLayout
            } else {
                wasTruncated = true
                val approxLineHeight = (fullLayout.height.toFloat() / max(1, fullLayout.lineCount))
                    .coerceAtLeast(44f)
                val maxAllowedLines = ((availableForMainText - 70f) / approxLineHeight)
                    .toInt()
                    .coerceAtLeast(4)
                buildStaticLayout(
                    text = highlightEntities(model.text),
                    paint = mainTextPaint,
                    width = CONTENT_WIDTH,
                    lineMultiplier = 1.28f,
                    maxLines = maxAllowedLines
                )
            }
        } else {
            null
        }

        val truncatedNoteLayout = if (wasTruncated) {
            buildStaticLayout(
                text = "… полный текст скопирован в буфер обмена",
                paint = footerPaint,
                width = CONTENT_WIDTH,
                lineMultiplier = 1.2f,
                maxLines = 2
            )
        } else {
            null
        }

        val mainTextHeight = (mainTextLayout?.height?.toFloat() ?: 0f) +
            if (truncatedNoteLayout != null) 14f + truncatedNoteLayout.height else 0f

        val totalHeight = (fixedOverhead + mainTextHeight)
            .roundToInt()
            .coerceIn(320, MAX_CARD_HEIGHT)

        val bitmap = Bitmap.createBitmap(CARD_WIDTH, totalHeight, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(COLOR_BG)

            var cursorY = PADDING_V

            // 1. Блок родительского твита (если текущий пост является ответом)
            if (parentBlock != null) {
                val avatarLeft = PADDING_H
                val avatarTop = cursorY
                drawCircularAvatar(
                    canvas = canvas,
                    bitmap = parentBlock.tweet.avatarBitmap,
                    fallbackName = parentBlock.tweet.authorName,
                    left = avatarLeft,
                    top = avatarTop,
                    size = PARENT_AVATAR_SIZE
                )

                val textStartX = PADDING_H + PARENT_AVATAR_SIZE + 24f
                val maxNameWidth = CARD_WIDTH - PADDING_H - textStartX
                drawInlineAuthorHeader(
                    canvas = canvas,
                    name = parentBlock.tweet.authorName,
                    handle = parentBlock.tweet.authorHandle,
                    startX = textStartX,
                    baselineY = avatarTop + 34f,
                    maxWidth = maxNameWidth,
                    namePaint = smallNamePaint,
                    handlePaint = smallHandlePaint
                )

                canvas.save()
                canvas.translate(textStartX, avatarTop + 50f)
                parentBlock.textLayout.draw(canvas)
                canvas.restore()

                val nextY = cursorY + parentSectionHeight

                // Вертикальная линия ветки между аватаром родительского и основного твита
                val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = COLOR_BORDER
                    strokeWidth = 5f
                    strokeCap = Paint.Cap.ROUND
                }
                val lineX = avatarLeft + PARENT_AVATAR_SIZE / 2f
                val lineStartY = avatarTop + PARENT_AVATAR_SIZE + 10f
                val lineEndY = nextY - 10f
                if (lineEndY > lineStartY) {
                    canvas.drawLine(lineX, lineStartY, lineX, lineEndY, linePaint)
                }

                cursorY = nextY
            } else if (!model.replyingToHandle.isNullOrBlank()) {
                val hint = highlightEntities("В ответ @${model.replyingToHandle.removePrefix("@")}")
                val hintLayout = buildStaticLayout(hint, replyHintPaint, CONTENT_WIDTH, 1.15f, 1)
                canvas.save()
                canvas.translate(PADDING_H, cursorY)
                hintLayout.draw(canvas)
                canvas.restore()
                cursorY += replyHintHeight
            }

            // 2. Шапка основного твита (аватар + имя + @handle)
            drawCircularAvatar(
                canvas = canvas,
                bitmap = model.avatarBitmap,
                fallbackName = model.authorName,
                left = PADDING_H,
                top = cursorY,
                size = MAIN_AVATAR_SIZE
            )
            val mainMetaX = PADDING_H + MAIN_AVATAR_SIZE + 24f
            val mainMetaMaxW = CARD_WIDTH - PADDING_H - mainMetaX
            val ellipsizedName = TextUtils.ellipsize(
                model.authorName.ifBlank { "X User" },
                authorNamePaint,
                mainMetaMaxW,
                TextUtils.TruncateAt.END
            ).toString()
            val formattedHandle = "@${model.authorHandle.removePrefix("@")}"
            val ellipsizedHandle = TextUtils.ellipsize(
                formattedHandle,
                authorHandlePaint,
                mainMetaMaxW,
                TextUtils.TruncateAt.END
            ).toString()

            canvas.drawText(ellipsizedName, mainMetaX, cursorY + 42f, authorNamePaint)
            canvas.drawText(ellipsizedHandle, mainMetaX, cursorY + 82f, authorHandlePaint)
            cursorY += mainHeaderHeight

            // 3. Основной текст твита
            if (mainTextLayout != null) {
                canvas.save()
                canvas.translate(PADDING_H, cursorY)
                mainTextLayout.draw(canvas)
                canvas.restore()
                cursorY += mainTextLayout.height
            }

            if (truncatedNoteLayout != null) {
                cursorY += 14f
                canvas.save()
                canvas.translate(PADDING_H, cursorY)
                truncatedNoteLayout.draw(canvas)
                canvas.restore()
                cursorY += truncatedNoteLayout.height
            }

            // 4. Вложенный блок цитируемого твита (quote)
            if (quoteBlock != null) {
                cursorY += 26f
                val quoteHeight = quoteSectionHeight - 26f
                val boxRect = RectF(
                    PADDING_H,
                    cursorY,
                    CARD_WIDTH - PADDING_H,
                    cursorY + quoteHeight
                )

                val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = COLOR_QUOTE_BG
                    style = Paint.Style.FILL
                }
                val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = COLOR_BORDER
                    style = Paint.Style.STROKE
                    strokeWidth = 2.5f
                }
                canvas.drawRoundRect(boxRect, QUOTE_RADIUS, QUOTE_RADIUS, fillPaint)
                canvas.drawRoundRect(boxRect, QUOTE_RADIUS, QUOTE_RADIUS, strokePaint)

                val innerX = PADDING_H + QUOTE_PADDING
                var innerY = cursorY + QUOTE_PADDING

                drawCircularAvatar(
                    canvas = canvas,
                    bitmap = quoteBlock.tweet.avatarBitmap,
                    fallbackName = quoteBlock.tweet.authorName,
                    left = innerX,
                    top = innerY,
                    size = QUOTE_AVATAR_SIZE
                )

                drawInlineAuthorHeader(
                    canvas = canvas,
                    name = quoteBlock.tweet.authorName,
                    handle = quoteBlock.tweet.authorHandle,
                    startX = innerX + QUOTE_AVATAR_SIZE + 16f,
                    baselineY = innerY + 35f,
                    maxWidth = quoteBlock.innerWidth - QUOTE_AVATAR_SIZE - 16f,
                    namePaint = smallNamePaint,
                    handlePaint = smallHandlePaint
                )

                innerY += QUOTE_AVATAR_SIZE + 16f
                canvas.save()
                canvas.translate(innerX, innerY)
                quoteBlock.textLayout.draw(canvas)
                canvas.restore()
                innerY += quoteBlock.textLayout.height

                if (quoteBlock.thumbnail != null && quoteBlock.thumbHeight > 0) {
                    innerY += 20f
                    val thumbRect = RectF(
                        innerX,
                        innerY,
                        innerX + quoteBlock.innerWidth,
                        innerY + quoteBlock.thumbHeight
                    )
                    drawRoundedBitmap(canvas, quoteBlock.thumbnail, thumbRect, radius = 16f)
                }

                cursorY += quoteHeight
            }

            // 5. Нижний разделитель и метаданные (дата + пометка вложений)
            cursorY += 32f
            val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = COLOR_BORDER
                strokeWidth = 2f
            }
            canvas.drawLine(PADDING_H, cursorY, CARD_WIDTH - PADDING_H, cursorY, dividerPaint)
            cursorY += 28f

            val footerParts = buildList {
                model.dateLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
                model.mediaBadgeLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
                add("X")
            }
            val footerText = TextUtils.ellipsize(
                footerParts.joinToString("  ·  "),
                footerPaint,
                CONTENT_WIDTH.toFloat(),
                TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(footerText, PADDING_H, cursorY + 26f, footerPaint)

            FileOutputStream(outputFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
        } finally {
            bitmap.recycle()
        }

        return CardRenderResult(file = outputFile, wasTruncated = wasTruncated)
    }

    private fun createTextPaint(sizePx: Float, color: Int, bold: Boolean = false): TextPaint {
        return TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            this.color = color
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun buildStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        lineMultiplier: Float,
        maxLines: Int
    ): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(100))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, lineMultiplier)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }

    /**
     * Подсвечивает @упоминания, #хэштеги и URL фирменным синим цветом X.
     */
    private fun highlightEntities(raw: String): CharSequence {
        val spannable = SpannableString(raw)
        HIGHLIGHT_REGEX.findAll(raw).forEach { match ->
            spannable.setSpan(
                ForegroundColorSpan(COLOR_ACCENT),
                match.range.first,
                match.range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return spannable
    }

    private fun drawInlineAuthorHeader(
        canvas: Canvas,
        name: String,
        handle: String,
        startX: Float,
        baselineY: Float,
        maxWidth: Float,
        namePaint: TextPaint,
        handlePaint: TextPaint
    ) {
        val safeName = name.ifBlank { "X User" }
        val safeHandle = " @${handle.removePrefix("@")}"
        val maxNameW = (maxWidth * 0.65f).coerceAtLeast(120f)
        val drawName = TextUtils.ellipsize(safeName, namePaint, maxNameW, TextUtils.TruncateAt.END).toString()
        val nameWidth = namePaint.measureText(drawName)
        canvas.drawText(drawName, startX, baselineY, namePaint)

        val remainingW = (maxWidth - nameWidth - 6f).coerceAtLeast(0f)
        if (remainingW > 40f) {
            val drawHandle = TextUtils.ellipsize(safeHandle, handlePaint, remainingW, TextUtils.TruncateAt.END)
                .toString()
            canvas.drawText(drawHandle, startX + nameWidth + 4f, baselineY, handlePaint)
        }
    }

    private fun drawCircularAvatar(
        canvas: Canvas,
        bitmap: Bitmap?,
        fallbackName: String,
        left: Float,
        top: Float,
        size: Float
    ) {
        val cx = left + size / 2f
        val cy = top + size / 2f
        val radius = size / 2f

        if (bitmap != null && !bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0) {
            val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val matrix = Matrix()
            val scale = max(size / bitmap.width.toFloat(), size / bitmap.height.toFloat())
            val dx = left + (size - bitmap.width * scale) / 2f
            val dy = top + (size - bitmap.height * scale) / 2f
            matrix.setScale(scale, scale)
            matrix.postTranslate(dx, dy)
            shader.setLocalMatrix(matrix)

            val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader }
            canvas.drawCircle(cx, cy, radius, avatarPaint)
            return
        }

        // Резервный круг с первой буквой имени автора при недоступности аватара
        val bgColor = AVATAR_FALLBACK_PALETTE[abs(fallbackName.hashCode()) % AVATAR_FALLBACK_PALETTE.size]
        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        canvas.drawCircle(cx, cy, radius, circlePaint)

        val initial = fallbackName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "X"
        val letterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size * 0.46f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val textBaseline = cy - (letterPaint.descent() + letterPaint.ascent()) / 2f
        canvas.drawText(initial, cx, textBaseline, letterPaint)
    }

    private fun drawRoundedBitmap(canvas: Canvas, bitmap: Bitmap, dest: RectF, radius: Float) {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val matrix = Matrix()
        val scale = max(dest.width() / bitmap.width.toFloat(), dest.height() / bitmap.height.toFloat())
        val dx = dest.left + (dest.width() - bitmap.width * scale) / 2f
        val dy = dest.top + (dest.height() - bitmap.height * scale) / 2f
        matrix.setScale(scale, scale)
        matrix.postTranslate(dx, dy)
        shader.setLocalMatrix(matrix)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader }
        canvas.drawRoundRect(dest, radius, radius, paint)
    }

    private fun calculateThumbnailHeight(thumb: Bitmap?, targetWidth: Int): Int {
        if (thumb == null || thumb.isRecycled || thumb.width <= 0 || thumb.height <= 0) return 0
        val aspectHeight = (targetWidth.toFloat() * thumb.height / thumb.width).roundToInt()
        return min(aspectHeight, QUOTE_THUMB_MAX_HEIGHT).coerceAtLeast(160)
    }

    private data class MeasuredParent(
        val tweet: TweetRenderModel,
        val textLayout: StaticLayout
    )

    private data class MeasuredQuote(
        val tweet: TweetRenderModel,
        val textLayout: StaticLayout,
        val thumbnail: Bitmap?,
        val innerWidth: Int,
        val thumbHeight: Int
    )
}