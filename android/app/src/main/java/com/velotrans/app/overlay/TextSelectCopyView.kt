package com.velotrans.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import uniffi.velotrans_core.OcrBox

/**
 * Mode 3: Universal OCR Text Selector & Copier.
 * Works on any image, game, video, manga, or app blocking native text selection.
 * - Tap individual pills OR drag/swipe across multiple lines in reading order.
 * - Toggle Word-level mode to pick individual words/phrases cleanly.
 * - Live toolbar: Copy Gốc, Dịch & Copy, Dịch Xem Ngay, Chọn Tất Cả, Bỏ Chọn.
 */
@SuppressLint("ViewConstructor")
class TextSelectCopyView(
    context: Context,
    lineBoxes: List<Pair<OcrBox, RectF>>,
    wordBoxes: List<Pair<OcrBox, RectF>>,
    private val onCopy: (String) -> Unit,
    private val onTranslateText: (text: String, onResult: (String) -> Unit) -> Unit,
    private val onDismiss: () -> Unit
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val lines = lineBoxes.sortedWith(compareBy({ (it.second.top / 24f).toInt() }, { it.second.left }))
    private val words = wordBoxes.sortedWith(compareBy({ (it.second.top / 18f).toInt() }, { it.second.left }))

    private var wordMode = false
    private val selectedIndices = linkedSetOf<Int>()
    private val canvasView: SelectorCanvasView
    private val toolbar: LinearLayout
    private val tvPreviewCount: TextView
    private val tvInlineTranslation: TextView

    init {
        isFocusableInTouchMode = true
        requestFocus()

        canvasView = SelectorCanvasView(context)
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // Top Bar (mode switch + close)
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1), Color.parseColor("#6638BDF8"))
            }
        }
        val tvHint = TextView(context).apply {
            text = "Chạm hoặc vuốt chọn chữ"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        val btnWordToggle = TextView(context).apply {
            text = "Từng từ"
            setTextColor(Color.parseColor("#F59E0B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            }
            setOnClickListener {
                wordMode = !wordMode
                selectedIndices.clear()
                text = if (wordMode) "Theo dòng" else "Từng từ"
                updateToolbar()
                canvasView.invalidate()
            }
        }
        val btnClose = TextView(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(10), dp(2), dp(4), dp(2))
            setOnClickListener { onDismiss() }
        }
        topBar.addView(tvHint)
        topBar.addView(btnWordToggle)
        topBar.addView(btnClose)
        addView(
            topBar,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = dp(42)
            }
        )

        // Bottom live floating toolbar
        toolbar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#F50F172A"))
                setStroke(dp(1), Color.parseColor("#88F59E0B"))
            }
            elevation = dp(12).toFloat()
        }

        tvPreviewCount = TextView(context).apply {
            text = "Đã chọn: 0 mục"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
        }
        tvInlineTranslation = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(6), 0, dp(6))
            maxLines = 6
        }

        val scrollRow = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        btnRow.addView(actionPill("Copy Gốc", "#38BDF8", "#04131D") {
            val txt = selectedText()
            if (txt.isNotEmpty()) onCopy(txt)
        })
        btnRow.addView(actionPill("Dịch & Copy", "#10B981", "#04131D") {
            val txt = selectedText()
            if (txt.isNotEmpty()) {
                tvInlineTranslation.visibility = View.VISIBLE
                tvInlineTranslation.text = "Đang dịch…"
                onTranslateText(txt) { tr ->
                    tvInlineTranslation.text = tr
                    onCopy(tr)
                }
            }
        })
        btnRow.addView(actionPill("Dịch Xem Ngay", "#F59E0B", "#04131D") {
            val txt = selectedText()
            if (txt.isNotEmpty()) {
                tvInlineTranslation.visibility = View.VISIBLE
                tvInlineTranslation.text = "Đang dịch…"
                onTranslateText(txt) { tr ->
                    tvInlineTranslation.text = tr
                }
            }
        })
        btnRow.addView(actionPill("Chọn tất cả", "#1E293B", "#E2E8F0") {
            val items = activeItems()
            selectedIndices.clear()
            for (i in items.indices) selectedIndices.add(i)
            updateToolbar()
            canvasView.invalidate()
        })
        btnRow.addView(actionPill("Bỏ chọn", "#1E293B", "#F43F5E") {
            selectedIndices.clear()
            tvInlineTranslation.visibility = View.GONE
            updateToolbar()
            canvasView.invalidate()
        })

        scrollRow.addView(btnRow)
        toolbar.addView(tvPreviewCount)
        toolbar.addView(tvInlineTranslation)
        toolbar.addView(scrollRow)

        addView(
            toolbar,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
                marginStart = dp(12)
                marginEnd = dp(12)
                bottomMargin = dp(24)
            }
        )
    }

    private fun activeItems(): List<Pair<OcrBox, RectF>> = if (wordMode) words else lines

    private fun selectedText(): String {
        val items = activeItems()
        val sep = if (wordMode) " " else "\n"
        return selectedIndices
            .sorted()
            .mapNotNull { items.getOrNull(it)?.first?.text }
            .joinToString(sep)
            .trim()
    }

    private fun updateToolbar() {
        val txt = selectedText()
        tvPreviewCount.text = if (selectedIndices.isEmpty()) {
            "Đã chọn: 0 mục"
        } else {
            "Đã chọn (${selectedIndices.size}): ${txt.replace('\n', ' ').take(90)}"
        }
    }

    private fun actionPill(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(8), dp(12), dp(8))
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onDismiss()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private inner class SelectorCanvasView(context: Context) : View(context) {

        private val scrimPaint = Paint().apply { color = Color.parseColor("#6605070B") }
        private val unselectedFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#33FFFFFF")
        }
        private val unselectedStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            color = Color.parseColor("#88CBD5E1")
        }
        private val selectedFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6638BDF8")
        }
        private val selectedStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.8f).toFloat()
            color = Color.parseColor("#FF38BDF8")
        }

        private var isSwiping = false
        private var swipeAddMode = true

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
            val items = activeItems()
            val r = dp(6).toFloat()
            items.forEachIndexed { idx, pair ->
                val rect = pair.second
                val selected = idx in selectedIndices
                canvas.drawRoundRect(rect, r, r, if (selected) selectedFill else unselectedFill)
                canvas.drawRoundRect(rect, r, r, if (selected) selectedStroke else unselectedStroke)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val items = activeItems()
            val x = event.x
            val y = event.y
            val hit = items.indexOfFirst {
                val r = it.second
                x >= r.left - dp(4) && x <= r.right + dp(4) && y >= r.top - dp(4) && y <= r.bottom + dp(4)
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isSwiping = true
                    if (hit >= 0) {
                        swipeAddMode = hit !in selectedIndices
                        if (swipeAddMode) selectedIndices.add(hit) else selectedIndices.remove(hit)
                        updateToolbar()
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isSwiping && hit >= 0) {
                        val changed = if (swipeAddMode) selectedIndices.add(hit) else selectedIndices.remove(hit)
                        if (changed) {
                            updateToolbar()
                            invalidate()
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isSwiping = false
                    return true
                }
                else -> return false
            }
        }
    }

    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dp(v: Float): Int = (v * density).toInt()
}
