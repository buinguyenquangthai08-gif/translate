package com.velotrans.app.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.velotrans.app.R
import kotlin.math.abs

/**
 * Ultra-minimalist draggable magnetic floating bubble with:
 * - Edge snapping & configurable idle opacity fade (3s idle)
 * - 1-tap language pill badge cycling AUTO -> EN -> KO -> ZH -> JA
 * - Single tap -> default quick action
 * - Long press or swipe inward -> compact 5-tool pill Action Dock
 * - Drag to bottom "X" dismiss zone -> hides cleanly to notification shade
 */
@SuppressLint("ViewConstructor")
class FloatingBubbleView(
    context: Context,
    private val windowManager: WindowManager,
    private val layoutParams: WindowManager.LayoutParams,
    private val screenWidth: () -> Int,
    private val screenHeight: () -> Int,
    private val idleOpacityPct: () -> Int,
    private val onSingleTap: () -> Unit,
    private val onCycleLang: () -> String,
    private val onDockAction: (DockAction) -> Unit,
    private val onDragStateChanged: (isDragging: Boolean, overDismiss: Boolean) -> Unit,
    private val onPositionSaved: (x: Int, y: Int) -> Unit,
    private val onDismissDropped: () -> Unit
) : LinearLayout(context) {

    enum class DockAction {
        FULLSCREEN, REGION, SELECT_COPY, AUTO_LIVE, CYCLE_LANG, OPEN_HISTORY, HIDE
    }

    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density

    private val mainOrb: LinearLayout
    private val langBadge: TextView
    private val dockContainer: LinearLayout

    private var dockExpanded = false
    private var isDragging = false
    private var longPressTriggered = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startParamX = 0
    private var startParamY = 0
    private var snappedLeft = false

    private val fadeRunnable = Runnable {
        if (!dockExpanded && !isDragging) {
            animate().alpha(idleOpacityPct().toFloat() / 100f).setDuration(260).start()
        }
    }

    private val longPressRunnable = Runnable {
        if (!isDragging) {
            longPressTriggered = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            toggleDock(true)
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false

        // --- Compact Main Floating Pill/Orb ---
        mainOrb = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            val sizePx = dp(50)
            minimumWidth = sizePx
            minimumHeight = sizePx
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(25).toFloat()
                setColor(Color.parseColor("#E6111827"))
                setStroke(dp(1.5f), Color.parseColor("#CC38BDF8"))
            }
            elevation = dp(8).toFloat()
        }

        val iconView = ImageView(context).apply {
            setImageResource(R.drawable.ic_tile_translate)
            setColorFilter(Color.parseColor("#38BDF8"))
            layoutParams = LayoutParams(dp(20), dp(20))
        }

        langBadge = TextView(context).apply {
            text = "AUTO"
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#3338BDF8"))
            }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(1)
            }
            setOnClickListener {
                wakeUp()
                val next = onCycleLang()
                updateLangBadge(next)
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                scheduleFade()
            }
        }

        mainOrb.addView(iconView)
        mainOrb.addView(langBadge)

        // --- Sleek Expandable 5-Tool Pill Action Dock ---
        dockContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#F20F172A"))
                setStroke(dp(1), Color.parseColor("#5538BDF8"))
            }
            elevation = dp(10).toFloat()
        }

        dockContainer.addView(buildDockButton(R.drawable.ic_tile_translate, "Tất cả", "#38BDF8") {
            toggleDock(false); onDockAction(DockAction.FULLSCREEN)
        })
        dockContainer.addView(buildDockButton(R.drawable.ic_crop, "Vùng", "#10B981") {
            toggleDock(false); onDockAction(DockAction.REGION)
        })
        dockContainer.addView(buildDockButton(R.drawable.ic_text_select, "Copy", "#F59E0B") {
            toggleDock(false); onDockAction(DockAction.SELECT_COPY)
        })
        dockContainer.addView(buildDockButton(R.drawable.ic_subtitles, "Auto", "#F43F5E") {
            toggleDock(false); onDockAction(DockAction.AUTO_LIVE)
        })
        dockContainer.addView(buildDockButton(R.drawable.ic_history, "L.Sử", "#94A3B8") {
            toggleDock(false); onDockAction(DockAction.OPEN_HISTORY)
        })
        dockContainer.addView(buildDockButton(R.drawable.ic_close, "Ẩn", "#F43F5E") {
            toggleDock(false); onDockAction(DockAction.HIDE)
        })

        addView(mainOrb)
        addView(dockContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })

        setupOrbTouch()
        scheduleFade()
    }

    private fun buildDockButton(
        iconRes: Int,
        label: String,
        tintHex: String,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(4), dp(7), dp(4))
            isClickable = true
            isFocusable = true
            val outValue = TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)
            setBackgroundResource(outValue.resourceId)
            val iv = ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(Color.parseColor(tintHex))
                layoutParams = LayoutParams(dp(19), dp(19))
            }
            val tv = TextView(context).apply {
                text = label
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                }
            }
            addView(iv)
            addView(tv)
            setOnClickListener {
                wakeUp()
                onClick()
            }
        }
    }

    fun updateLangBadge(code: String) {
        langBadge.text = code.uppercase().take(4)
    }

    fun wakeUp() {
        handler.removeCallbacks(fadeRunnable)
        animate().alpha(1f).setDuration(120).start()
    }

    fun scheduleFade() {
        handler.removeCallbacks(fadeRunnable)
        if (!dockExpanded && !isDragging) {
            handler.postDelayed(fadeRunnable, 3_000L)
        }
    }

    fun toggleDock(expand: Boolean) {
        if (dockExpanded == expand) return
        dockExpanded = expand
        removeAllViews()
        if (snappedLeft) {
            addView(mainOrb)
            addView(dockContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            })
        } else {
            addView(dockContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
            addView(mainOrb)
        }
        dockContainer.visibility = if (expand) View.VISIBLE else View.GONE
        if (expand) {
            wakeUp()
            // Keep dock inside screen bounds
            layoutParams.x = if (snappedLeft) dp(6) else (screenWidth() - dp(6)).coerceAtLeast(0)
            layoutParams.gravity = (if (snappedLeft) Gravity.START else Gravity.END) or Gravity.TOP
            safeUpdateLayout()
        } else {
            layoutParams.gravity = Gravity.START or Gravity.TOP
            layoutParams.x = if (snappedLeft) dp(6) else (screenWidth() - dp(56)).coerceAtLeast(0)
            safeUpdateLayout()
            scheduleFade()
        }
    }

    fun isDockOpen(): Boolean = dockExpanded

    fun snapInitialPosition(savedX: Int, savedY: Int) {
        val sw = screenWidth()
        val sh = screenHeight()
        val defaultY = (sh * 0.34f).toInt()
        val targetY = if (savedY in 0..sh) savedY.coerceIn(dp(40), sh - dp(120)) else defaultY
        snappedLeft = savedX in 0 until (sw / 2)
        layoutParams.gravity = Gravity.START or Gravity.TOP
        layoutParams.x = if (snappedLeft) dp(6) else (sw - dp(56)).coerceAtLeast(0)
        layoutParams.y = targetY
        safeUpdateLayout()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupOrbTouch() {
        mainOrb.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wakeUp()
                    isDragging = false
                    longPressTriggered = false
                    downRawX = event.rawX
                    downRawY = event.rawY
                    if (dockExpanded) {
                        return@setOnTouchListener true
                    }
                    layoutParams.gravity = Gravity.START or Gravity.TOP
                    startParamX = layoutParams.x
                    startParamY = layoutParams.y
                    handler.postDelayed(longPressRunnable, 360L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (dockExpanded || longPressTriggered) return@setOnTouchListener true

                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        // Swipe inward toward center opens the VIP Action Dock smoothly
                        val swipingInward = (snappedLeft && dx > dp(34) && abs(dy) < dp(26)) ||
                            (!snappedLeft && dx < -dp(34) && abs(dy) < dp(26))
                        if (swipingInward) {
                            handler.removeCallbacks(longPressRunnable)
                            longPressTriggered = true
                            toggleDock(true)
                            return@setOnTouchListener true
                        }
                        handler.removeCallbacks(longPressRunnable)
                        isDragging = true
                    }

                    if (isDragging) {
                        val sw = screenWidth()
                        val sh = screenHeight()
                        layoutParams.x = (startParamX + dx.toInt()).coerceIn(0, (sw - dp(52)).coerceAtLeast(0))
                        layoutParams.y = (startParamY + dy.toInt()).coerceIn(dp(24), (sh - dp(64)).coerceAtLeast(0))
                        safeUpdateLayout()
                        val overDismiss = isOverDismissZone(event.rawX, event.rawY)
                        onDragStateChanged(true, overDismiss)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (isDragging) {
                        val overDismiss = isOverDismissZone(event.rawX, event.rawY)
                        onDragStateChanged(false, false)
                        isDragging = false
                        if (overDismiss) {
                            onDismissDropped()
                        } else {
                            snapToEdge()
                        }
                    } else if (!longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                        if (dockExpanded) {
                            toggleDock(false)
                        } else {
                            onSingleTap()
                            scheduleFade()
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun isOverDismissZone(rawX: Float, rawY: Float): Boolean {
        val sw = screenWidth()
        val sh = screenHeight()
        val cx = sw * 0.5f
        val cy = sh - dp(84).toFloat()
        val dx = rawX - cx
        val dy = rawY - cy
        return (dx * dx + dy * dy) <= (dp(62) * dp(62))
    }

    private fun snapToEdge() {
        val sw = screenWidth()
        val curX = layoutParams.x
        snappedLeft = (curX + dp(25)) < sw / 2
        val targetX = if (snappedLeft) dp(6) else (sw - dp(56)).coerceAtLeast(0)
        val animator = ValueAnimator.ofInt(curX, targetX).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                layoutParams.x = it.animatedValue as Int
                safeUpdateLayout()
            }
        }
        animator.start()
        onPositionSaved(targetX, layoutParams.y)
        scheduleFade()
    }

    private fun safeUpdateLayout() {
        if (isAttachedToWindow) {
            try {
                windowManager.updateViewLayout(this, layoutParams)
            } catch (_: Exception) {
            }
        }
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    private fun dp(value: Int): Int = (value * density).toInt()
    private fun dp(value: Float): Int = (value * density).toInt()
}
