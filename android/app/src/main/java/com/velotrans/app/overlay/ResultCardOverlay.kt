package com.velotrans.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.velotrans.app.R
import kotlin.math.abs

/**
 * Draggable & pinnable Floating Result Card shown after Region Snip translate.
 * Features:
 * - Toggleable editable Original text (fix OCR typo & re-translate)
 * - Copy Dịch / Copy Gốc / Copy Cả Hai
 * - TTS pronunciation, Pin toggle (keeps floating while using app underneath), Save Favorite
 */
@SuppressLint("ViewConstructor")
class ResultCardOverlay(
    context: Context,
    private val windowManager: WindowManager,
    private val wmParams: WindowManager.LayoutParams,
    initialOriginal: String,
    initialTranslated: String,
    private var detectedLang: String,
    private val targetLang: String,
    private val onRetranslate: (newText: String, onResult: (String, String) -> Unit) -> Unit,
    private val onCopy: (String) -> Unit,
    private val onSpeak: (String, String) -> Unit,
    private val onSaveFavorite: (orig: String, trans: String, srcLang: String, dstLang: String) -> Unit,
    private val onPinChanged: (pinned: Boolean) -> Unit,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private var currentOriginal = initialOriginal
    private var currentTranslated = initialTranslated
    private var isPinned = false
    private var isFavorited = false
    private var showOriginalEditor = false

    private val tvHeader: TextView
    private val etOriginal: EditText
    private val btnRetranslate: TextView
    private val tvTranslated: TextView
    private val btnPin: ImageButton
    private val btnFav: ImageButton

    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0

    init {
        orientation = VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor("#F50F172A"))
            setStroke(dp(1.2f), Color.parseColor("#8838BDF8"))
        }
        elevation = dp(12).toFloat()

        // Drag handle header row
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        tvHeader = TextView(context).apply {
            text = "${detectedLang.uppercase()} → ${targetLang.uppercase()}"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnToggleOrig = TextView(context).apply {
            text = "Gốc / Sửa"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#1E293B"))
            }
            setOnClickListener {
                showOriginalEditor = !showOriginalEditor
                etOriginal.visibility = if (showOriginalEditor) View.VISIBLE else View.GONE
                btnRetranslate.visibility = if (showOriginalEditor) View.VISIBLE else View.GONE
                // Request focusable window flag when editing text
                val wmLp = this@ResultCardOverlay.wmParams
                wmLp.flags = if (showOriginalEditor) {
                    wmLp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                } else {
                    wmLp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                }
                safeUpdateLayout()
                if (showOriginalEditor) etOriginal.requestFocus() else etOriginal.clearFocus()
            }
        }

        btnPin = ImageButton(context).apply {
            setImageResource(R.drawable.ic_pin)
            setColorFilter(Color.parseColor("#94A3B8"))
            background = null
            layoutParams = LayoutParams(dp(30), dp(30)).apply { marginStart = dp(4) }
            setOnClickListener {
                isPinned = !isPinned
                setColorFilter(Color.parseColor(if (isPinned) "#10B981" else "#94A3B8"))
                backgroundDrawableStroke(isPinned)
                onPinChanged(isPinned)
            }
        }

        btnFav = ImageButton(context).apply {
            setImageResource(R.drawable.ic_star_outline)
            setColorFilter(Color.parseColor("#F59E0B"))
            background = null
            layoutParams = LayoutParams(dp(30), dp(30))
            setOnClickListener {
                isFavorited = !isFavorited
                setImageResource(if (isFavorited) R.drawable.ic_star_filled else R.drawable.ic_star_outline)
                if (isFavorited) {
                    onSaveFavorite(currentOriginal, currentTranslated, detectedLang, targetLang)
                }
            }
        }

        val btnClose = ImageButton(context).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(Color.parseColor("#94A3B8"))
            background = null
            layoutParams = LayoutParams(dp(30), dp(30))
            setOnClickListener { onClose() }
        }

        header.addView(tvHeader)
        header.addView(btnToggleOrig)
        header.addView(btnPin)
        header.addView(btnFav)
        header.addView(btnClose)
        attachDrag(header)
        addView(header)

        // Toggleable Original Text Editor
        etOriginal = EditText(context).apply {
            setText(initialOriginal)
            setTextColor(Color.parseColor("#CBD5E1"))
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            visibility = View.GONE
            maxLines = 4
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        addView(etOriginal)

        btnRetranslate = TextView(context).apply {
            text = "↻ Dịch lại"
            visibility = View.GONE
            setTextColor(Color.parseColor("#04131D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#38BDF8"))
            }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
                gravity = Gravity.END
            }
            setOnClickListener {
                val edited = etOriginal.text?.toString()?.trim().orEmpty()
                if (edited.isEmpty()) return@setOnClickListener
                currentOriginal = edited
                tvTranslated.text = "Đang dịch lại…"
                onRetranslate(edited) { newTrans, newDet ->
                    currentTranslated = newTrans
                    detectedLang = newDet
                    tvHeader.text = "${detectedLang.uppercase()} → ${targetLang.uppercase()}"
                    tvTranslated.text = newTrans
                }
            }
        }
        addView(btnRetranslate)

        // Translation Output
        tvTranslated = TextView(context).apply {
            text = initialTranslated
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(10), 0, dp(10))
            setTextIsSelectable(true)
            maxLines = 8
        }
        addView(tvTranslated)

        // Bottom 1-Tap Action Bar
        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(pillBtn("Copy Dịch", "#38BDF8", "#04131D") { onCopy(currentTranslated) })
        actions.addView(pillBtn("Copy Gốc", "#1E293B", "#E2E8F0") { onCopy(currentOriginal) })
        actions.addView(pillBtn("Cả hai", "#1E293B", "#E2E8F0") {
            onCopy("$currentOriginal\n$currentTranslated")
        })

        val spacer = View(context).apply { layoutParams = LayoutParams(0, 1, 1f) }
        val btnTts = ImageButton(context).apply {
            setImageResource(R.drawable.ic_tts)
            setColorFilter(Color.parseColor("#38BDF8"))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#1E293B"))
            }
            layoutParams = LayoutParams(dp(34), dp(34))
            setOnClickListener { onSpeak(currentTranslated, targetLang) }
        }
        actions.addView(spacer)
        actions.addView(btnTts)
        addView(actions)
    }

    private fun backgroundDrawableStroke(pinned: Boolean) {
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor("#F50F172A"))
            setStroke(
                dp(1.3f),
                Color.parseColor(if (pinned) "#CC10B981" else "#8838BDF8")
            )
        }
    }

    private fun pillBtn(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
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

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(view: View) {
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startX = wmParams.x
                    startY = wmParams.y
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (abs(dx) > 4 || abs(dy) > 4) {
                        wmParams.x = startX + dx.toInt()
                        wmParams.y = (startY + dy.toInt()).coerceAtLeast(dp(24))
                        safeUpdateLayout()
                        true
                    } else false
                }
                else -> false
            }
        }
    }

    private fun safeUpdateLayout() {
        if (isAttachedToWindow) {
            try {
                windowManager.updateViewLayout(this, wmParams)
            } catch (_: Exception) {
            }
        }
    }

    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dp(v: Float): Int = (v * density).toInt()
}
