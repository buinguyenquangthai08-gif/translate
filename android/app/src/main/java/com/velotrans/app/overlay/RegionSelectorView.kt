package com.velotrans.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Mode 2: Interactive Region / Area Snip overlay.
 * Drag to draw a fresh rectangle, or drag corner handles to refine; releasing triggers instant OCR + translate.
 */
@SuppressLint("ViewConstructor")
class RegionSelectorView(
    context: Context,
    private val onRegionSelected: (Rect) -> Unit,
    private val onCancel: () -> Unit
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val canvasView: SnipCanvasView

    init {
        isFocusableInTouchMode = true
        requestFocus()

        canvasView = SnipCanvasView(context)
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val hint = TextView(context).apply {
            text = "Kéo để khoanh vùng cần dịch"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1), Color.parseColor("#8838BDF8"))
            }
        }
        addView(
            hint,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = dp(44)
            }
        )

        val btnCancel = TextView(context).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E61E293B"))
                setStroke(dp(1), Color.parseColor("#66F43F5E"))
            }
            setOnClickListener { onCancel() }
        }
        addView(
            btnCancel,
            LayoutParams(dp(40), dp(40)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(42)
                marginEnd = dp(16)
            }
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onCancel()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private inner class SnipCanvasView(context: Context) : View(context) {

        private val scrimPaint = Paint().apply { color = Color.parseColor("#8805070B") }
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.2f).toFloat()
            color = Color.parseColor("#38BDF8")
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#10B981")
        }

        private val selRect = RectF()
        private var hasRect = false
        private var dragStartX = 0f
        private var dragStartY = 0f
        private var activeHandle = -1 // 0=TL,1=TR,2=BL,3=BR,-1=draw new

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
            if (hasRect && selRect.width() > 2f && selRect.height() > 2f) {
                val r = dp(10).toFloat()
                canvas.drawRoundRect(selRect, r, r, clearPaint)
                canvas.drawRoundRect(selRect, r, r, borderPaint)
                val hr = dp(6.5f).toFloat()
                canvas.drawCircle(selRect.left, selRect.top, hr, handlePaint)
                canvas.drawCircle(selRect.right, selRect.top, hr, handlePaint)
                canvas.drawCircle(selRect.left, selRect.bottom, hr, handlePaint)
                canvas.drawCircle(selRect.right, selRect.bottom, hr, handlePaint)
            }
        }

        private fun hitHandle(x: Float, y: Float): Int {
            if (!hasRect) return -1
            val tol = dp(24).toFloat()
            return when {
                abs(x - selRect.left) < tol && abs(y - selRect.top) < tol -> 0
                abs(x - selRect.right) < tol && abs(y - selRect.top) < tol -> 1
                abs(x - selRect.left) < tol && abs(y - selRect.bottom) < tol -> 2
                abs(x - selRect.right) < tol && abs(y - selRect.bottom) < tol -> 3
                else -> -1
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x.coerceIn(0f, width.toFloat())
            val y = event.y.coerceIn(0f, height.toFloat())
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeHandle = hitHandle(x, y)
                    if (activeHandle == -1) {
                        dragStartX = x
                        dragStartY = y
                        selRect.set(x, y, x, y)
                        hasRect = true
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    when (activeHandle) {
                        0 -> { selRect.left = x; selRect.top = y }
                        1 -> { selRect.right = x; selRect.top = y }
                        2 -> { selRect.left = x; selRect.bottom = y }
                        3 -> { selRect.right = x; selRect.bottom = y }
                        else -> selRect.set(
                            min(dragStartX, x),
                            min(dragStartY, y),
                            max(dragStartX, x),
                            max(dragStartY, y)
                        )
                    }
                    selRect.sort()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    selRect.sort()
                    if (selRect.width() >= dp(28) && selRect.height() >= dp(18)) {
                        onRegionSelected(
                            Rect(
                                selRect.left.roundToInt(),
                                selRect.top.roundToInt(),
                                selRect.right.roundToInt(),
                                selRect.bottom.roundToInt()
                            )
                        )
                    } else {
                        hasRect = false
                        invalidate()
                    }
                    activeHandle = -1
                    return true
                }
                else -> return false
            }
        }
    }

    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dp(v: Float): Int = (v * density).toInt()
}
