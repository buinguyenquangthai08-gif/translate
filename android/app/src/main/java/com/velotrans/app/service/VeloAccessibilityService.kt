package com.velotrans.app.service

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.Toast
import com.velotrans.app.R
import com.velotrans.app.VeloApp
import com.velotrans.app.core.AccessibilityCaptureController
import com.velotrans.app.core.BackgroundColorSampler
import com.velotrans.app.overlay.AutoTranslateOverlay
import com.velotrans.app.overlay.FloatingBubbleView
import com.velotrans.app.overlay.FullScreenOverlayView
import com.velotrans.app.overlay.RegionSelectorView
import com.velotrans.app.overlay.ResultCardOverlay
import com.velotrans.app.overlay.TextSelectCopyView
import com.velotrans.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.velotrans_core.OcrBox

/**
 * Sole ultra-lightweight runtime host for VeloTrans Zero-Cast.
 *
 * - Hosts all floating overlays directly via TYPE_ACCESSIBILITY_OVERLAY (no SYSTEM_ALERT_WINDOW).
 * - Captures silent instant snapshots via AccessibilityService.takeScreenshot() (no MediaProjection).
 * - Subscribes ONLY to typeWindowStateChanged for 0% idle CPU.
 */
class VeloAccessibilityService : AccessibilityService() {

    private val app: VeloApp by lazy { application as VeloApp }
    private val container by lazy { app.container }
    private val windowManager by lazy { getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var captureController: AccessibilityCaptureController

    private var bubbleView: FloatingBubbleView? = null
    private var dismissZoneView: TextView? = null
    private var activeFullOverlay: View? = null
    private var activeResultCard: ResultCardOverlay? = null
    private var activeLoadingPill: TextView? = null
    private var autoOverlay: AutoTranslateOverlay? = null

    private var autoLoopJob: Job? = null
    private var pinnedResultCard = false

    private val overlayType: Int
        get() = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        captureController = AccessibilityCaptureController(this)
        // Auto-show bubble cleanly when user enables the service.
        showBubbleInternal()
        onStateChanged?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: minimal typeWindowStateChanged subscription guarantees 0% idle CPU.
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        if (instance === this) {
            instance = null
        }
        bubbleVisibleState = false
        clearOverlays(keepPinnedCard = false)
        updateDismissZone(false, false)
        bubbleView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        bubbleView = null
        if (::captureController.isInitialized) {
            captureController.release()
        }
        container.ocrManager.closeIdleRecognizers(forceAll = true)
        container.ttsHelper.shutdown()
        serviceScope.cancel()
        onStateChanged?.invoke()
    }

    // --- Bubble lifecycle ---

    private fun showBubbleInternal() {
        if (bubbleView != null) {
            bubbleView?.visibility = View.VISIBLE
            bubbleView?.updateLangBadge(container.prefs.sourceLang)
            bubbleVisibleState = true
            onStateChanged?.invoke()
            return
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        val bubble = FloatingBubbleView(
            context = this,
            windowManager = windowManager,
            layoutParams = params,
            screenWidth = { captureController.currentScreenSize().first },
            screenHeight = { captureController.currentScreenSize().second },
            idleOpacityPct = { container.prefs.bubbleIdleOpacityPct },
            onSingleTap = { dispatchMode(container.prefs.defaultTapAction) },
            onCycleLang = { container.prefs.cycleSourceLang() },
            onDockAction = { act ->
                when (act) {
                    FloatingBubbleView.DockAction.FULLSCREEN -> dispatchMode("fullscreen")
                    FloatingBubbleView.DockAction.REGION -> dispatchMode("region")
                    FloatingBubbleView.DockAction.SELECT_COPY -> dispatchMode("select_copy")
                    FloatingBubbleView.DockAction.AUTO_LIVE -> dispatchMode("auto")
                    FloatingBubbleView.DockAction.CYCLE_LANG -> {
                        val next = container.prefs.cycleSourceLang()
                        bubbleView?.updateLangBadge(next)
                    }
                    FloatingBubbleView.DockAction.OPEN_HISTORY -> {
                        startActivity(Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            putExtra("open_tab", "history")
                        })
                    }
                    FloatingBubbleView.DockAction.HIDE -> hideBubbleInternal()
                }
            },
            onDragStateChanged = { dragging, over -> updateDismissZone(dragging, over) },
            onPositionSaved = { x, y ->
                container.prefs.lastBubbleX = x
                container.prefs.lastBubbleY = y
            },
            onDismissDropped = { hideBubbleInternal() }
        )

        bubble.updateLangBadge(container.prefs.sourceLang)
        try {
            windowManager.addView(bubble, params)
            bubble.snapInitialPosition(container.prefs.lastBubbleX, container.prefs.lastBubbleY)
            bubbleView = bubble
            bubbleVisibleState = true
            onStateChanged?.invoke()
        } catch (_: Exception) {
            toast("Không thể hiển thị bong bóng nổi")
        }
    }

    private fun hideBubbleInternal() {
        clearOverlays(keepPinnedCard = false)
        bubbleView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        bubbleView = null
        bubbleVisibleState = false
        container.ocrManager.closeIdleRecognizers(forceAll = true)
        onStateChanged?.invoke()
    }

    private fun refreshLangInternal() {
        bubbleView?.updateLangBadge(container.prefs.sourceLang)
    }

    private fun setOverlaysVisibleForShot(visible: Boolean) {
        val vis = if (visible) View.VISIBLE else View.INVISIBLE
        bubbleView?.visibility = vis
        activeLoadingPill?.visibility = vis
        autoOverlay?.setBannerVisibilityForCapture(visible)
    }

    private fun updateDismissZone(visible: Boolean, highlighted: Boolean) {
        if (!visible) {
            dismissZoneView?.let {
                try { windowManager.removeView(it) } catch (_: Exception) {}
            }
            dismissZoneView = null
            return
        }
        if (dismissZoneView == null) {
            val d = resources.displayMetrics.density
            val size = (58 * d).toInt()
            val v = TextView(this).apply {
                text = "✕"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                gravity = Gravity.CENTER
            }
            val lp = WindowManager.LayoutParams(
                size,
                size,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = (54 * d).toInt()
            }
            windowManager.addView(v, lp)
            dismissZoneView = v
        }
        dismissZoneView?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(if (highlighted) "#EEF43F5E" else "#CC1E293B"))
            setStroke(
                (2 * resources.displayMetrics.density).toInt(),
                Color.parseColor(if (highlighted) "#FFFFFFFF" else "#AA94A3B8")
            )
        }
    }

    // --- Mode Dispatcher ---

    private fun dispatchMode(mode: String) {
        showBubbleInternal()
        when (mode) {
            "fullscreen" -> runFullScreenCapture()
            "region" -> showRegionSelector()
            "select_copy" -> runTextSelectCopyCapture()
            "auto" -> startAutoLiveSubtitle()
        }
    }

    // --- Mode 1: Full-Screen In-Place Translate ---

    private fun runFullScreenCapture() {
        clearOverlays(keepPinnedCard = true)

        // Optional 0ms native Accessibility node fast path (when user prefers it and native text exists)
        if (container.prefs.accessibilityFirst) {
            val a11yBoxes = extractVisibleTextBoxes(packageName)
            if (a11yBoxes.size >= 3) {
                runFullScreenFromBoxes(a11yBoxes)
                return
            }
        }

        showLoading("Đang quét màn hình…")
        serviceScope.launch {
            val frame = captureController.captureFrame(
                setOverlaysVisible = { v ->
                    bubbleView?.visibility = if (v) View.VISIBLE else View.INVISIBLE
                    activeLoadingPill?.visibility = if (v) View.VISIBLE else View.INVISIBLE
                },
                maxWidth = container.prefs.maxCaptureWidth()
            )
            if (frame == null) {
                hideLoading()
                toast("Không chụp được màn hình — hãy thử lại sau 1 giây")
                return@launch
            }

            try {
                val ocrOut = container.ocrManager.recognize(frame.bitmap)
                if (ocrOut.boxes.isEmpty()) {
                    hideLoading()
                    toast(getString(R.string.no_text_detected))
                    return@launch
                }

                val merged = withContext(Dispatchers.Default) {
                    container.nativeBridge.mergeOcrBoxes(ocrOut.boxes)
                }

                val styles = merged.map { blk ->
                    BackgroundColorSampler.sample(
                        frame.bitmap,
                        blk.x.toInt(),
                        blk.y.toInt(),
                        (blk.x + blk.w).toInt(),
                        (blk.y + blk.h).toInt()
                    )
                }

                showLoading("Đang dịch ${merged.size} khối…")
                val translated = container.nativeBridge.translateMergedBlocks(merged)
                hideLoading()

                val rendered = translated.mapIndexed { idx, blk ->
                    val rect = RectF(
                        frame.offsetX + blk.x * frame.scaleX,
                        frame.offsetY + blk.y * frame.scaleY,
                        frame.offsetX + (blk.x + blk.w) * frame.scaleX,
                        frame.offsetY + (blk.y + blk.h) * frame.scaleY
                    )
                    FullScreenOverlayView.RenderedBlock(
                        block = blk,
                        screenRect = rect,
                        style = styles.getOrElse(idx) {
                            BackgroundColorSampler.StyleSample(Color.argb(235, 17, 24, 39), Color.WHITE)
                        }
                    )
                }

                presentFullScreenOverlay(rendered)
            } catch (_: Exception) {
                hideLoading()
                toast(getString(R.string.error_network))
            } finally {
                if (!frame.bitmap.isRecycled) frame.bitmap.recycle()
            }
        }
    }

    private fun runFullScreenFromBoxes(boxes: List<OcrBox>) {
        showLoading("Đang dịch nhanh (0ms)…")
        serviceScope.launch {
            try {
                val merged = withContext(Dispatchers.Default) {
                    container.nativeBridge.mergeOcrBoxes(boxes)
                }
                val translated = container.nativeBridge.translateMergedBlocks(merged)
                hideLoading()
                val rendered = translated.map { blk ->
                    val rect = RectF(blk.x, blk.y, blk.x + blk.w, blk.y + blk.h)
                    val style = BackgroundColorSampler.StyleSample(
                        Color.argb(238, 15, 23, 42),
                        Color.rgb(248, 250, 252)
                    )
                    FullScreenOverlayView.RenderedBlock(blk, rect, style)
                }
                presentFullScreenOverlay(rendered)
            } catch (_: Exception) {
                hideLoading()
                toast(getString(R.string.error_network))
            }
        }
    }

    private fun presentFullScreenOverlay(blocks: List<FullScreenOverlayView.RenderedBlock>) {
        if (blocks.isEmpty()) {
            toast(getString(R.string.no_text_detected))
            return
        }
        val view = FullScreenOverlayView(
            context = this,
            items = blocks,
            onCopy = { copyToClipboard(it) },
            onSpeak = { txt, lang -> container.ttsHelper.speak(txt, lang) },
            onAddGlossary = { src, lang ->
                removeActiveFullOverlay()
                startActivity(Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra("open_tab", "glossary")
                    putExtra("glossary_source", src)
                    putExtra("glossary_lang", lang)
                })
            },
            onDismiss = { removeActiveFullOverlay() }
        )
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(view, lp)
        activeFullOverlay = view
    }

    // --- Mode 2: Region / Area Snip Translate ---

    private fun showRegionSelector() {
        clearOverlays(keepPinnedCard = true)
        val view = RegionSelectorView(
            context = this,
            onRegionSelected = { rect ->
                removeActiveFullOverlay()
                captureAndTranslateRegion(rect)
            },
            onCancel = { removeActiveFullOverlay() }
        )
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(view, lp)
        activeFullOverlay = view
    }

    private fun captureAndTranslateRegion(rect: Rect) {
        showLoading("Đang dịch vùng chọn…")
        serviceScope.launch {
            val frame = captureController.captureFrame(
                setOverlaysVisible = { v ->
                    bubbleView?.visibility = if (v) View.VISIBLE else View.INVISIBLE
                    activeLoadingPill?.visibility = if (v) View.VISIBLE else View.INVISIBLE
                },
                maxWidth = null,
                cropRect = rect
            )
            if (frame == null) {
                hideLoading()
                toast("Không thể chụp vùng chọn — hãy thử lại sau 1 giây")
                return@launch
            }
            try {
                val ocrOut = container.ocrManager.recognize(frame.bitmap)
                val merged = withContext(Dispatchers.Default) {
                    container.nativeBridge.mergeOcrBoxes(ocrOut.boxes)
                }
                val combinedOrig = merged.joinToString("\n") { it.text }.trim()
                if (combinedOrig.isEmpty()) {
                    hideLoading()
                    toast(getString(R.string.no_text_detected))
                    return@launch
                }

                val res = container.nativeBridge.translateText(combinedOrig, saveToHistory = true)
                hideLoading()
                showResultCard(rect, res.original, res.translated, res.detectedLang, res.targetLang)
            } catch (_: Exception) {
                hideLoading()
                toast(getString(R.string.error_network))
            } finally {
                if (!frame.bitmap.isRecycled) frame.bitmap.recycle()
            }
        }
    }

    private fun showResultCard(
        anchor: Rect,
        original: String,
        translated: String,
        detectedLang: String,
        targetLang: String
    ) {
        activeResultCard?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        pinnedResultCard = false

        val (sw, sh) = captureController.currentScreenSize()
        val cardW = (sw * 0.88f).toInt().coerceAtLeast(dp(260))
        val targetY = if (anchor.bottom + dp(180) < sh) {
            anchor.bottom + dp(10)
        } else {
            (anchor.top - dp(180)).coerceAtLeast(dp(44))
        }

        val lp = WindowManager.LayoutParams(
            cardW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (sw - cardW) / 2
            y = targetY
        }

        val card = ResultCardOverlay(
            context = this,
            windowManager = windowManager,
            wmParams = lp,
            initialOriginal = original,
            initialTranslated = translated,
            detectedLang = detectedLang,
            targetLang = targetLang,
            onRetranslate = { edited, cb ->
                serviceScope.launch {
                    try {
                        val r = container.nativeBridge.translateText(edited, saveToHistory = true)
                        cb(r.translated, r.detectedLang)
                    } catch (_: Exception) {
                        cb(getString(R.string.error_network), detectedLang)
                    }
                }
            },
            onCopy = { copyToClipboard(it) },
            onSpeak = { t, l -> container.ttsHelper.speak(t, l) },
            onSaveFavorite = { o, t, sl, dl ->
                serviceScope.launch {
                    container.nativeBridge.saveHistory(o, t, sl, dl, true)
                    toast(getString(R.string.saved_favorite))
                }
            },
            onPinChanged = { pinned -> pinnedResultCard = pinned },
            onClose = {
                activeResultCard?.let {
                    try { windowManager.removeView(it) } catch (_: Exception) {}
                }
                activeResultCard = null
                pinnedResultCard = false
            }
        )
        windowManager.addView(card, lp)
        activeResultCard = card
    }

    // --- Mode 3: Universal OCR Text Selector & Copier ---

    private fun runTextSelectCopyCapture() {
        clearOverlays(keepPinnedCard = true)
        showLoading("Đang nhận diện dòng chữ…")
        serviceScope.launch {
            val frame = captureController.captureFrame(
                setOverlaysVisible = { v ->
                    bubbleView?.visibility = if (v) View.VISIBLE else View.INVISIBLE
                    activeLoadingPill?.visibility = if (v) View.VISIBLE else View.INVISIBLE
                },
                maxWidth = container.prefs.maxCaptureWidth()
            )
            if (frame == null) {
                hideLoading()
                toast("Không thể chụp màn hình — hãy thử lại sau 1 giây")
                return@launch
            }
            try {
                val ocrOut = container.ocrManager.recognize(frame.bitmap)
                hideLoading()
                if (ocrOut.boxes.isEmpty()) {
                    toast(getString(R.string.no_text_detected))
                    return@launch
                }

                val lines = ocrOut.boxes.map { b ->
                    b to RectF(
                        frame.offsetX + b.x * frame.scaleX,
                        frame.offsetY + b.y * frame.scaleY,
                        frame.offsetX + (b.x + b.w) * frame.scaleX,
                        frame.offsetY + (b.y + b.h) * frame.scaleY
                    )
                }
                val words = ocrOut.wordBoxes.map { b ->
                    b to RectF(
                        frame.offsetX + b.x * frame.scaleX,
                        frame.offsetY + b.y * frame.scaleY,
                        frame.offsetX + (b.x + b.w) * frame.scaleX,
                        frame.offsetY + (b.y + b.h) * frame.scaleY
                    )
                }

                val view = TextSelectCopyView(
                    context = this@VeloAccessibilityService,
                    lineBoxes = lines,
                    wordBoxes = words,
                    onCopy = { copyToClipboard(it) },
                    onTranslateText = { txt, cb ->
                        serviceScope.launch {
                            try {
                                val r = container.nativeBridge.translateText(txt, saveToHistory = true)
                                cb(r.translated)
                            } catch (_: Exception) {
                                cb(getString(R.string.error_network))
                            }
                        }
                    },
                    onDismiss = { removeActiveFullOverlay() }
                )

                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    overlayType,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                )
                windowManager.addView(view, lp)
                activeFullOverlay = view
            } catch (_: Exception) {
                hideLoading()
                toast("Lỗi nhận diện chữ")
            } finally {
                if (!frame.bitmap.isRecycled) frame.bitmap.recycle()
            }
        }
    }

    // --- Mode 4: Auto Live-Subtitle / Game Dialogue (dHash + >=1100ms throttle) ---

    private fun startAutoLiveSubtitle() {
        clearOverlays(keepPinnedCard = true)
        stopAutoLoop()
        container.nativeBridge.resetFrameDiff()

        val (sw, sh) = captureController.currentScreenSize()
        val overlay = AutoTranslateOverlay(
            context = this,
            windowManager = windowManager,
            screenWidth = sw,
            screenHeight = sh,
            overlayType = overlayType,
            onTogglePause = { paused ->
                if (!paused) container.nativeBridge.resetFrameDiff()
            },
            onCopyLast = { copyToClipboard(it) },
            onFrameChanged = { container.nativeBridge.resetFrameDiff() },
            onClose = { stopAutoLoop() }
        )
        overlay.show()
        autoOverlay = overlay

        autoLoopJob = serviceScope.launch {
            while (isActive && autoOverlay != null) {
                val interval = container.prefs.autoIntervalMs.coerceIn(1_100L, 4_000L)
                val current = autoOverlay ?: break
                if (current.isCurrentlyPaused()) {
                    delay(interval)
                    continue
                }

                val rect = current.getCaptureRect()
                if (rect == null || rect.width() < 20 || rect.height() < 20) {
                    delay(interval)
                    continue
                }

                val frame = captureController.captureFrame(
                    setOverlaysVisible = { v -> setOverlaysVisibleForShot(v) },
                    maxWidth = container.prefs.maxCaptureWidth(),
                    cropRect = rect
                )
                if (frame == null) {
                    delay(interval)
                    continue
                }

                try {
                    val gray = withContext(Dispatchers.Default) {
                        BackgroundColorSampler.toGrayscale9x8(frame.bitmap)
                    }
                    val diff = container.nativeBridge.checkLiveFrameChange(gray, threshold = 5u)
                    if (diff.changed) {
                        val ocrOut = container.ocrManager.recognize(frame.bitmap)
                        val merged = withContext(Dispatchers.Default) {
                            container.nativeBridge.mergeOcrBoxes(ocrOut.boxes)
                        }
                        val joined = merged.joinToString(" ") { it.text }.trim()
                        if (joined.isNotEmpty()) {
                            val res = container.nativeBridge.translateText(joined, saveToHistory = false)
                            current.updateSubtitle(res.translated)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    if (!frame.bitmap.isRecycled) frame.bitmap.recycle()
                }
                delay(interval)
            }
        }
    }

    private fun stopAutoLoop() {
        autoLoopJob?.cancel()
        autoLoopJob = null
        autoOverlay?.dismiss()
        autoOverlay = null
    }

    // --- Fast 0ms Native Accessibility Node Reader ---

    fun extractVisibleTextBoxes(selfPackage: String): List<OcrBox> {
        val root = rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() == selfPackage) return emptyList()

        val out = mutableListOf<OcrBox>()
        val seenKeys = HashSet<String>(64)
        val rect = Rect()
        traverse(root, selfPackage, out, seenKeys, rect, 0)
        return out
    }

    private fun traverse(
        node: AccessibilityNodeInfo,
        selfPackage: String,
        out: MutableList<OcrBox>,
        seenKeys: MutableSet<String>,
        rect: Rect,
        depth: Int
    ) {
        if (depth > 24 || out.size >= 120) return
        if (!node.isVisibleToUser) return
        if (node.packageName?.toString() == selfPackage) return

        val txt = node.text?.toString()?.trim()
        if (!txt.isNullOrEmpty() && txt.length <= 600 && node.childCount == 0) {
            node.getBoundsInScreen(rect)
            if (rect.width() > 8 && rect.height() > 8 && rect.top >= 0 && rect.left >= 0) {
                val key = "${rect.left / 4}_${rect.top / 4}_${txt.hashCode()}"
                if (seenKeys.add(key)) {
                    out.add(
                        OcrBox(
                            x = rect.left.toFloat(),
                            y = rect.top.toFloat(),
                            w = rect.width().toFloat(),
                            h = rect.height().toFloat(),
                            text = txt,
                            angle = 0f,
                            confidence = 1.0f
                        )
                    )
                }
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            traverse(child, selfPackage, out, seenKeys, rect, depth + 1)
        }
    }

    // --- UI Utility Helpers ---

    private fun showLoading(msg: String) {
        if (activeLoadingPill != null) {
            activeLoadingPill?.text = msg
            return
        }
        val pill = TextView(this).apply {
            text = msg
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#E60F172A"))
                setStroke(dp(1), Color.parseColor("#AA38BDF8"))
            }
            elevation = dp(10).toFloat()
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        windowManager.addView(pill, lp)
        activeLoadingPill = pill
    }

    private fun hideLoading() {
        activeLoadingPill?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        activeLoadingPill = null
    }

    private fun removeActiveFullOverlay() {
        activeFullOverlay?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        activeFullOverlay = null
    }

    private fun clearOverlays(keepPinnedCard: Boolean) {
        hideLoading()
        removeActiveFullOverlay()
        stopAutoLoop()
        if (!keepPinnedCard || !pinnedResultCard) {
            activeResultCard?.let {
                try { windowManager.removeView(it) } catch (_: Exception) {}
            }
            activeResultCard = null
            pinnedResultCard = false
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("VeloTrans", text))
        toast(getString(R.string.copied))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        @Volatile
        private var instance: VeloAccessibilityService? = null

        @Volatile
        private var bubbleVisibleState: Boolean = false

        @Volatile
        var onStateChanged: (() -> Unit)? = null

        fun isServiceRunning(): Boolean = instance != null

        fun isBubbleVisible(): Boolean = instance != null && bubbleVisibleState

        fun showBubble() {
            instance?.showBubbleInternal()
        }

        fun hideBubble() {
            instance?.hideBubbleInternal()
        }

        fun toggleBubble(): Boolean {
            val svc = instance ?: return false
            if (bubbleVisibleState) {
                svc.hideBubbleInternal()
            } else {
                svc.showBubbleInternal()
            }
            return bubbleVisibleState
        }

        fun triggerMode(mode: String) {
            instance?.dispatchMode(mode)
        }

        fun refreshLang() {
            instance?.refreshLangInternal()
        }
    }
}
