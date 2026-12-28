package com.velotrans.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.velotrans.app.R
import kotlin.math.abs

/**
 * Mode 4: Live Subtitle / Game Dialogue Auto-Translate overlay controller.
 * Manages two lightweight overlay windows:
 * 1) Translucent resizable target frame (switches to FLAG_NOT_TOUCHABLE when locked so game taps pass through!).
 * 2) Compact floating control + subtitle banner (Pause/Resume, Copy Last, Lock/Unlock, Position, Close).
 */
class AutoTranslateOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val overlayType: Int,
    private val onTogglePause: (paused: Boolean) -> Unit,
    private val onCopyLast: (String) -> Unit,
    private val onFrameChanged: () -> Unit,
    private val onClose: () -> Unit
) {

    private val density = context.resources.displayMetrics.density
    private var frameView: FrameTargetView? = null
    private var frameParams: WindowManager.LayoutParams? = null
    private var bannerView: LinearLayout? = null
    private var bannerParams: WindowManager.LayoutParams? = null
    private var tvSubtitle: TextView? = null
    private var btnPause: ImageButton? = null
    private var btnLock: ImageButton? = null

    private var isLocked = false
    private var isPaused = false
    private var lastSubtitle = ""
    private var bannerPosMode = 0 // 0=above, 1=bottom, 2=inside

    fun show() {
        val defaultW = (screenWidth * 0.84f).toInt().coerceAtLeast(dp(220))
        val defaultH = dp(110)
        val defaultX = (screenWidth - defaultW) / 2
        val defaultY = (screenHeight * 0.68f).toInt()

        val fParams = WindowManager.LayoutParams(
            defaultW,
            defaultH,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = defaultX
            y = defaultY
        }

        val fView = FrameTargetView(context, fParams)
        frameParams = fParams
        frameView = fView
        windowManager.addView(fView, fParams)

        val bParams = WindowManager.LayoutParams(
            defaultW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = defaultX
            y = (defaultY - dp(86)).coerceAtLeast(dp(36))
        }

        val banner = buildBanner()
        bannerParams = bParams
        bannerView = banner
        windowManager.addView(banner, bParams)
    }

    private fun buildBanner(): LinearLayout {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#E60A0D12"))
                setStroke(dp(1), Color.parseColor("#88F43F5E"))
            }
            elevation = dp(10).toFloat()
        }

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val tvBadge = TextView(context).apply {
            text = "● LIVE"
            setTextColor(Color.parseColor("#F43F5E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        btnLock = iconCtrl(R.drawable.ic_unlock, "#10B981") { toggleLock() }
        btnPause = iconCtrl(R.drawable.ic_pause, "#F59E0B") {
            isPaused = !isPaused
            btnPause?.setImageResource(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause)
            onTogglePause(isPaused)
        }
        val btnCopy = iconCtrl(R.drawable.ic_copy, "#38BDF8") {
            if (lastSubtitle.isNotBlank()) onCopyLast(lastSubtitle)
        }
        val btnPos = TextView(context).apply {
            text = "↕"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(7), 0, dp(7), 0)
            setOnClickListener {
                bannerPosMode = (bannerPosMode + 1) % 3
                syncBannerPosition()
            }
        }
        val btnClose = iconCtrl(R.drawable.ic_close, "#F43F5E") { onClose() }

        controls.addView(tvBadge)
        controls.addView(btnLock)
        controls.addView(btnPause)
        controls.addView(btnPos)
        controls.addView(btnCopy)
        controls.addView(btnClose)

        tvSubtitle = TextView(context).apply {
            text = "Đặt khung vào vùng phụ đề / hội thoại game…"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(5), 0, dp(2))
            maxLines = 4
        }

        root.addView(controls)
        root.addView(tvSubtitle)
        return root
    }

    private fun iconCtrl(iconRes: Int, tintHex: String, onClick: () -> Unit): ImageButton {
        return ImageButton(context).apply {
            setImageResource(iconRes)
            setColorFilter(Color.parseColor(tintHex))
            background = null
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(4) }
            setOnClickListener { onClick() }
        }
    }

    private fun toggleLock() {
        isLocked = !isLocked
        btnLock?.setImageResource(if (isLocked) R.drawable.ic_lock else R.drawable.ic_unlock)
        val fParams = frameParams ?: return
        val fView = frameView ?: return
        fParams.flags = if (isLocked) {
            fParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            fParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        fView.setLockedVisual(isLocked)
        safeUpdate(fView, fParams)
    }

    private fun syncBannerPosition() {
        val fParams = frameParams ?: return
        val bParams = bannerParams ?: return
        val bView = bannerView ?: return
        bParams.width = fParams.width
        bParams.x = fParams.x
        bParams.y = when (bannerPosMode) {
            0 -> (fParams.y - dp(86)).coerceAtLeast(dp(32)) // above frame
            1 -> (screenHeight - dp(128)).coerceAtLeast(dp(100)) // bottom dock
            else -> fParams.y // inside frame
        }
        safeUpdate(bView, bParams)
    }

    fun updateSubtitle(text: String) {
        if (text.isBlank()) return
        lastSubtitle = text
        tvSubtitle?.text = text
    }

    fun getCaptureRect(): Rect? {
        val fp = frameParams ?: return null
        return Rect(fp.x, fp.y, fp.x + fp.width, fp.y + fp.height)
    }

    fun setBannerVisibilityForCapture(visible: Boolean) {
        // Keep frame border hidden during screenshot only if banner is inside frame.
        val vis = if (visible) View.VISIBLE else View.INVISIBLE
        if (bannerPosMode == 2) {
            bannerView?.visibility = vis
        }
        frameView?.visibility = vis
    }

    fun isCurrentlyPaused(): Boolean = isPaused

    fun dismiss() {
        frameView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        bannerView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        frameView = null
        bannerView = null
        frameParams = null
        bannerParams = null
    }

    private fun safeUpdate(view: View, params: WindowManager.LayoutParams) {
        if (view.isAttachedToWindow) {
            try { windowManager.updateViewLayout(view, params) } catch (_: Exception) {}
        }
    }

    @SuppressLint("ViewConstructor")
    private inner class FrameTargetView(
        context: Context,
        private val params: WindowManager.LayoutParams
    ) : FrameLayout(context) {

        private val resizeHandle: View
        private var startX = 0
        private var startY = 0
        private var startW = 0
        private var startH = 0
        private var downRawX = 0f
        private var downRawY = 0f

        init {
            setLockedVisual(false)

            resizeHandle = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#CC38BDF8"))
                }
            }
            addView(
                resizeHandle,
                LayoutParams(dp(22), dp(22)).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                    marginEnd = dp(2)
                    bottomMargin = dp(2)
                }
            )

            attachMove()
            attachResize()
        }

        fun setLockedVisual(locked: Boolean) {
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor(if (locked) "#0D000000" else "#220A0D12"))
                setStroke(
                    dp(if (locked) 1f else 2f),
                    Color.parseColor(if (locked) "#4438BDF8" else "#CC38BDF8")
                )
            }
            resizeHandle.visibility = if (locked) View.GONE else View.VISIBLE
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun attachMove() {
            setOnTouchListener { _, e ->
                if (isLocked) return@setOnTouchListener false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = e.rawX; downRawY = e.rawY
                        startX = params.x; startY = params.y
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downRawX
                        val dy = e.rawY - downRawY
                        if (abs(dx) > 2 || abs(dy) > 2) {
                            params.x = (startX + dx.toInt()).coerceIn(0, (screenWidth - params.width).coerceAtLeast(0))
                            params.y = (startY + dy.toInt()).coerceIn(dp(24), (screenHeight - params.height).coerceAtLeast(0))
                            safeUpdate(this, params)
                            syncBannerPosition()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        onFrameChanged()
                        true
                    }
                    else -> false
                }
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun attachResize() {
            resizeHandle.setOnTouchListener { _, e ->
                if (isLocked) return@setOnTouchListener false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = e.rawX; downRawY = e.rawY
                        startW = params.width; startH = params.height
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - downRawX).toInt()
                        val dy = (e.rawY - downRawY).toInt()
                        params.width = (startW + dx).coerceIn(dp(140), screenWidth - params.x)
                        params.height = (startH + dy).coerceIn(dp(56), screenHeight - params.y)
                        safeUpdate(this, params)
                        syncBannerPosition()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        onFrameChanged()
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dp(v: Float): Int = (v * density).toInt()
}
