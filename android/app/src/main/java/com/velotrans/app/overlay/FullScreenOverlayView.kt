package com.velotrans.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.velotrans.app.R
import com.velotrans.app.core.BackgroundColorSampler
import uniffi.velotrans_core.TranslatedBlock
import kotlin.math.max
import kotlin.math.min

/**
 * Mode 1: Hardware-accelerated in-place translation Canvas overlay.
 * - Matches original background color via median edge sampling & WCAG contrasting text color.
 * - Auto-fits Vietnamese translations dynamically using StaticLayout so text never clips.
 * - Expands narrow vertical manga (tategaki) bubbles gracefully into readable horizontal overlays.
 * - Interactive tap-to-inspect bar: Copy Gốc, Copy Dịch, Đọc TTS, Sửa Glossary.
 */
@SuppressLint("ViewConstructor")
class FullScreenOverlayView(
    context: Context,
    private val items: List<RenderedBlock>,
    private val onCopy: (String) -> Unit,
    private val onSpeak: (String, String) -> Unit,
    private val onAddGlossary: (source: String, lang: String) -> Unit,
    private val onDismiss: () -> Unit
) : FrameLayout(context) {

    data class RenderedBlock(
        val block: TranslatedBlock,
        val screenRect: RectF,
        val style: BackgroundColorSampler.StyleSample
    )

    private val density = resources.displayMetrics.density
    private var selectedIndex: Int = -1
    private val canvasView: InPlaceCanvasView
    private val inspectorBar: LinearLayout
    private val tvInspOriginal: TextView
    private val tvInspTranslated: TextView

    init {
        isFocusableInTouchMode = true
        requestFocus()

        canvasView = InPlaceCanvasView(context)
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // Floating Close (X) pill in top-right
        val closeBtn = TextView(context).apply {
            text = "✕ Đóng"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#E6111827"))
                setStroke(dp(1), Color.parseColor("#8838BDF8"))
            }
            elevation = dp(8).toFloat()
            setOnClickListener { onDismiss() }
        }
        addView(
            closeBtn,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(42)
                marginEnd = dp(16)
            }
        )

        // Subtle info chip top-left
        val countChip = TextView(context).apply {
            text = "${items.size} vùng dịch • chạm để xem gốc"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#CC0F172A"))
            }
        }
        addView(
            countChip,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = dp(42)
                marginStart = dp(16)
            }
        )

        // Bottom mini floating Inspector Bar
        inspectorBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#F50F172A"))
                setStroke(dp(1), Color.parseColor("#8838BDF8"))
            }
            elevation = dp(12).toFloat()
        }

        tvInspOriginal = TextView(context).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 3
        }
        tvInspTranslated = TextView(context).apply {
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(8))
            maxLines = 5
        }

        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actionsRow.addView(chipBtn("Copy Gốc", "#1E293B", "#E2E8F0") {
            currentSelected()?.let { onCopy(it.block.original) }
        })
        actionsRow.addView(chipBtn("Copy Dịch", "#38BDF8", "#04131D") {
            currentSelected()?.let { onCopy(it.block.translated) }
        })
        actionsRow.addView(chipBtn("Sửa Glossary", "#10B981", "#04131D") {
            currentSelected()?.let { onAddGlossary(it.block.original, it.block.detectedLang) }
        })

        val ttsBtn = ImageButton(context).apply {
            setImageResource(R.drawable.ic_tts)
            setColorFilter(Color.parseColor("#38BDF8"))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LayoutParams(dp(34), dp(34)).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                currentSelected()?.let { onSpeak(it.block.translated, "vi") }
            }
        }
        actionsRow.addView(ttsBtn)

        inspectorBar.addView(tvInspOriginal)
        inspectorBar.addView(tvInspTranslated)
        inspectorBar.addView(actionsRow)

        addView(
            inspectorBar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
                marginStart = dp(14)
                marginEnd = dp(14)
                bottomMargin = dp(28)
            }
        )
    }

    private fun chipBtn(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(7), dp(11), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor(bgHex))
            }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun currentSelected(): RenderedBlock? = items.getOrNull(selectedIndex)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onDismiss()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private inner class InPlaceCanvasView(context: Context) : View(context) {

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.parseColor("#38BDF8")
        }
        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val drawRects = mutableListOf<RectF>()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Subtle dim scrim so translated text pops smoothly over busy games/UI
            canvas.drawColor(Color.argb(36, 0, 0, 0))
            drawRects.clear()

            val pad = dp(4).toFloat()
            val maxW = width.toFloat().coerceAtLeast(100f)

            items.forEachIndexed { idx, item ->
                val raw = item.screenRect
                val boxRect = RectF(raw)

                // Vertical manga (Tategaki) boxes are narrow & tall: widen smoothly for Vietnamese text
                if (item.block.isVertical && boxRect.width() < dp(125)) {
                    val cx = boxRect.centerX()
                    val targetW = max(dp(120).toFloat(), min(dp(220).toFloat(), boxRect.height() * 0.85f))
                    boxRect.left = (cx - targetW / 2f).coerceAtLeast(dp(6).toFloat())
                    boxRect.right = (boxRect.left + targetW).coerceAtMost(maxW - dp(6).toFloat())
                }

                // Slight breathing margin so original glyphs are completely covered
                boxRect.inset(-pad, -pad * 0.6f)
                boxRect.left = boxRect.left.coerceAtLeast(dp(2).toFloat())
                boxRect.right = boxRect.right.coerceAtMost(maxW - dp(2).toFloat())
                boxRect.top = boxRect.top.coerceAtLeast(dp(2).toFloat())

                val availW = (boxRect.width() - pad * 1.6f).toInt().coerceAtLeast(dp(28))
                val availH = (boxRect.height() - pad).toInt().coerceAtLeast(dp(18))

                val layout = fitStaticLayout(item.block.translated, availW, availH, item.style.textColor)
                val neededH = layout.height + pad * 1.6f
                if (neededH > boxRect.height()) {
                    val diff = neededH - boxRect.height()
                    boxRect.top = (boxRect.top - diff * 0.25f).coerceAtLeast(dp(2).toFloat())
                    boxRect.bottom = (boxRect.bottom + diff * 0.75f).coerceAtMost(height.toFloat() - dp(4))
                }

                val r = min(dp(10).toFloat(), boxRect.height() * 0.28f)
                bgPaint.color = item.style.bgColor
                canvas.drawRoundRect(boxRect, r, r, bgPaint)

                if (idx == selectedIndex) {
                    canvas.drawRoundRect(boxRect, r, r, strokePaint)
                }

                canvas.save()
                val tx = boxRect.left + (boxRect.width() - layout.width) * 0.5f
                val ty = boxRect.top + (boxRect.height() - layout.height) * 0.5f
                canvas.translate(tx, ty)
                layout.draw(canvas)
                canvas.restore()

                drawRects.add(RectF(boxRect))
            }
        }

        private fun fitStaticLayout(text: String, widthPx: Int, maxHeightPx: Int, color: Int): StaticLayout {
            textPaint.color = color
            var sizePx = (maxHeightPx * 0.72f).coerceIn(dp(10.5f).toFloat(), dp(22f).toFloat())
            val minSizePx = dp(9.5f).toFloat()

            var chosen = buildLayout(text, widthPx, sizePx)
            while (sizePx > minSizePx && chosen.height > maxHeightPx * 1.35f) {
                sizePx -= 1.2f
                chosen = buildLayout(text, widthPx, sizePx)
            }
            return chosen
        }

        private fun buildLayout(text: String, widthPx: Int, sizePx: Float): StaticLayout {
            textPaint.textSize = sizePx
            return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, widthPx)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.05f)
                .build()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val tx = event.x
                val ty = event.y
                val hit = drawRects.indexOfFirst { it.contains(tx, ty) }
                if (hit >= 0) {
                    selectedIndex = hit
                    val sel = items[hit].block
                    tvInspOriginal.text = sel.original
                    tvInspTranslated.text = sel.translated
                    inspectorBar.visibility = View.VISIBLE
                    invalidate()
                } else if (inspectorBar.visibility == View.VISIBLE) {
                    selectedIndex = -1
                    inspectorBar.visibility = View.GONE
                    invalidate()
                } else {
                    onDismiss()
                }
                return true
            }
            return true
        }
    }

    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dp(v: Float): Int = (v * density).toInt()
}
