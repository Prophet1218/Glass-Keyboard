package com.example.glasskeyboard

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.icu.text.BreakIterator
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.util.concurrent.Executors

/** Process-wide learned-word stores (shared by the keyboard and the settings screen). */
object Shared {
    private val dicts = HashMap<String, UserDict>()

    @Synchronized
    fun userDict(ctx: Context, lang: String): UserDict =
        dicts.getOrPut(lang) { UserDict(java.io.File(ctx.filesDir, "user_$lang.tsv")) }
}

/** Window background: transparent, but fills everything below the keyboard sheet (gesture bar area). */
class BelowSheetFill(private val root: View, color: Int) : android.graphics.drawable.Drawable() {
    private val paint = android.graphics.Paint().apply { this.color = color }

    override fun draw(canvas: Canvas) {
        val loc = IntArray(2)
        root.getLocationInWindow(loc)
        val top = (loc[1] + root.height).toFloat()
        val b = bounds
        if (root.height > 0 && top < b.bottom) canvas.drawRect(b.left.toFloat(), top, b.right.toFloat(), b.bottom.toFloat(), paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** Root of the input view: transparent margin on top (for balloons), then the glass sheet. */
class KeyboardRoot(context: Context, val panel: View, val overlay: View) : ViewGroup(context) {
    var theme: GlassTheme? = null
        set(v) {
            field = v
            invalidate()
        }
    /** No transparent margin above the sheet: an invisible band would push the app's content. */
    val extraTop = 0
    /** Height of the navigation bar below the sheet when the keyboard draws behind it. */
    var bottomInset = 0
        set(v) {
            if (field != v) {
                field = v
                requestLayout()
            }
        }

    init {
        setWillNotDraw(false)
        addView(panel)
        addView(overlay)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        panel.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val total = panel.measuredHeight + extraTop + bottomInset
        overlay.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(total, MeasureSpec.EXACTLY))
        setMeasuredDimension(w, total)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val h = b - t
        panel.layout(0, h - bottomInset - panel.measuredHeight, r - l, h - bottomInset)
        overlay.layout(0, 0, r - l, h)
    }

    /** 0 glass, 1 glass fading to solid at the bottom edge, 2 solid (under the gesture handle) */
    var navFill = 1
        set(v) {
            field = v
            invalidate()
        }
    private val navPaint = android.graphics.Paint()

    override fun onDraw(canvas: Canvas) {
        val t = theme ?: return
        val nav = bottomInset.toFloat()
        if (nav > 0f && navFill > 0) {
            // Under the gesture handle most apps paint their own (often black) bar, which shows
            // through the see-through sheet as a dark band. An opaque backing in the sheet's own
            // colour hides it: either faded in over a short distance or solid.
            val col = t.panelBottom or 0xFF000000.toInt()
            val h = height.toFloat()
            val top = h - nav
            if (navFill == 1) {
                val fade = 18f * resources.displayMetrics.density
                navPaint.shader = android.graphics.LinearGradient(0f, top - fade, 0f, top + nav * 0.35f, col and 0x00FFFFFF, col, android.graphics.Shader.TileMode.CLAMP)
                canvas.drawRect(0f, top - fade, width.toFloat(), h, navPaint)
                navPaint.shader = null
            } else {
                navPaint.color = col
                canvas.drawRect(0f, top, width.toFloat(), h, navPaint)
            }
        }
        t.drawPanel(canvas, 0f, panel.top.toFloat(), width.toFloat(), height.toFloat())
    }

    private var openAnim: ValueAnimator? = null

    /** Whether the open animation is still running. */
    val opening: Boolean get() = openAnim?.isRunning == true

    private fun parts(): List<View> {
        val g = panel as? ViewGroup ?: return listOf(panel)
        return List(g.childCount) { g.getChildAt(it) }
    }

    /**
     * Opening animation. The system already slides the keyboard window in together with the app,
     * so the glass sheet itself stays in place; the keys and the suggestion bar animate inside it
     * (clipped to the sheet) — no empty band in front of the app.
     */
    fun playOpen(type: Int, ms: Int) {
        openAnim?.cancel()
        resetParts()
        if (type == 4 || ms <= 0) return
        val h = (if (panel.height > 0) panel.height else panel.measuredHeight).toFloat()
        if (h <= 0f) return
        val views = parts()
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = ms.toLong()
        anim.interpolator = when (type) {
            1 -> OvershootInterpolator(1.15f)
            2 -> DecelerateInterpolator(2f)
            3 -> AccelerateDecelerateInterpolator()
            else -> DecelerateInterpolator(2.6f) // fast start, slowing down gradually
        }
        fun apply(f: Float) {
            for (v in views) {
                if (type == 2) {
                    v.alpha = f.coerceIn(0f, 1f)
                    val s = 0.94f + 0.06f * f
                    v.pivotX = v.width / 2f
                    v.pivotY = v.height.toFloat()
                    v.scaleX = s
                    v.scaleY = s
                } else {
                    v.translationY = (1f - f) * h * 0.55f
                    v.alpha = (0.25f + f).coerceIn(0f, 1f)
                }
            }
        }
        anim.addUpdateListener { apply(it.animatedValue as Float) }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                resetParts()
            }
        })
        openAnim = anim
        apply(0f)
        anim.start()
    }

    private fun resetParts() {
        for (v in parts()) {
            v.translationY = 0f
            v.alpha = 1f
            v.scaleX = 1f
            v.scaleY = 1f
        }
    }
}

class GlassKeyboardService : InputMethodService(), KeyboardActions, EmojiActions {

    private class Correction(val original: String, val corrected: String, val sep: String)
    private class Analysis(val word: String, val prev: String?, val allow: Boolean, val result: Engine.Result)

    private lateinit var prefs: Prefs
    private var theme: GlassTheme? = null
    private var root: KeyboardRoot? = null
    private lateinit var kb: KeyboardView
    private lateinit var bar: CandidateBar
    private lateinit var emoji: EmojiView
    private lateinit var overlay: PopupOverlay

    private val engines = HashMap<String, Engine>()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var lang = "hu"
    private var shift = 0
    private var lastShiftTap = 0L
    private var layoutKind = LayoutKind.LETTERS
    private var field = FieldKind.TEXT
    private var numericLayout: LayoutKind? = null
    private var suggestionsActive = true
    private var correctionActive = true
    private var learning = true
    private var capsAllowed = true
    private var enterAction = EditorInfo.IME_ACTION_NONE

    private var lastCorrection: Correction? = null
    private var lastSpaceAt = 0L
    private var autoSpace = false
    private var analyzeSeq = 0
    private var cached: Analysis? = null
    private var vibrator: Vibrator? = null
    private var audio: AudioManager? = null

    private val refreshRunnable = Runnable {
        // one read of the text before the cursor serves both the shift state and the suggestions
        // (each read is a synchronous round trip to the app)
        val before = lazy(LazyThreadSafetyMode.NONE) { textBefore() }
        updateShift(before)
        updateSuggestions(before)
    }

    /** The field's selection as onUpdateSelection last reported it; -1 while it is not known. */
    private var selStart = -1
    private var selEnd = -1

    /** The work queued on the worker for the suggestions, valid while [pendingSeq] is current. */
    private var pendingKey: String? = null
    private var pendingSeq = -1
    private val saveRunnable = Runnable { worker.execute { saveDicts() } }
    private val restoreSpaceLabel = Runnable { if (::kb.isInitialized) kb.spaceLabel = "" }

    private val navGuard = NavBarGuard()
    private lateinit var clips: ClipStore
    private lateinit var clipPanel: ClipboardPanel
    private lateinit var gifPanel: GifPanel
    private lateinit var gifBar: GifSearchBar
    /** Non-null while a GIF search is being typed: the keys type into it instead of the app. */
    private var gifQuery: StringBuilder? = null
    private var clipListener: android.content.ClipboardManager.OnPrimaryClipChangedListener? = null

    override fun onCreate() {
        // own window theme: draws its own system-bar backgrounds, no translucent/black nav scrim
        setTheme(R.style.ImeTheme)
        super.onCreate()
        // edge to edge on every version: the sheet itself runs under the navigation bar
        if (Build.VERSION.SDK_INT >= 30) window?.window?.setDecorFitsSystemWindows(false)
        prefs = Prefs(this)
        DiagLog.installCrashLogger(this)
        Ui.load(this)
        lang = prefs.language
        @Suppress("DEPRECATION")
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        clips = ClipStore(prefs)
        // read the learned words off the main thread now, not on the first key press
        val first = lang
        worker.execute {
            try {
                Shared.userDict(this, first)
                Shared.userDict(this, if (first == "hu") "en" else "hu")
            } catch (_: Exception) {
            }
        }
        // remember what gets copied (the active keyboard is allowed to read the clipboard)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        if (cm != null) {
            val l = android.content.ClipboardManager.OnPrimaryClipChangedListener { captureClip(cm) }
            cm.addPrimaryClipChangedListener(l)
            clipListener = l
        }
    }

    private fun captureClip(cm: android.content.ClipboardManager? = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager) {
        try {
            val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            if (!text.isNullOrBlank()) clips.add(text)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        clipListener?.let { (getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)?.removePrimaryClipChangedListener(it) }
        saveDicts()
        worker.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ engines

    private fun engine(l: String = lang): Engine = engines.getOrPut(l) {
        val afd = assets.openFd("$l.dict")
        val buf = FileInputStream(afd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
        val proper = try {
            assets.open("proper_$l.txt").bufferedReader(Charsets.UTF_8).readLines()
        } catch (_: Exception) {
            emptyList()
        }
        val e = Engine(l == "hu", Dict(buf), Shared.userDict(this, l), proper)
        e.setAggressiveness(prefs.acStrength)
        // 0.0.13: drop typos that older versions learned by mistake (once per language)
        // 1.3: learned accent-less words ("mukodik") kept the accents from being put back
        val flag2 = "pruned_accents_v130_$l"
        if (!prefs.sp.getBoolean(flag2, false)) {
            prefs.sp.edit().putBoolean(flag2, true).apply()
            worker.execute {
                try {
                    if (e.pruneAccentTypos() > 0) Shared.userDict(this, l).save()
                } catch (_: Exception) {
                }
            }
        }
        val flag = "pruned_typos_v13_$l"
        if (!prefs.sp.getBoolean(flag, false)) {
            prefs.sp.edit().putBoolean(flag, true).apply()
            worker.execute {
                try {
                    if (e.pruneLearnedTypos() > 0) Shared.userDict(this, l).save()
                } catch (_: Exception) {
                }
            }
        }
        e
    }

    private fun saveDicts() {
        Shared.userDict(this, "hu").save()
        Shared.userDict(this, "en").save()
    }

    private fun enabledLangs(): List<String> {
        val l = ArrayList<String>()
        // the phone's language first (Hungarian if the phone is Hungarian, otherwise English)
        Ui.load(this)
        val phoneHu = Ui.hu
        if (phoneHu && prefs.hungarianEnabled) l += "hu"
        if (prefs.englishEnabled) l += "en"
        if (!phoneHu && prefs.hungarianEnabled) l += "hu"
        if (l.isEmpty()) l += if (phoneHu) "hu" else "en"
        return l
    }

    private val hu get() = lang == "hu"

    // ------------------------------------------------------------------ views

    override fun onCreateInputView(): View {
        overlay = PopupOverlay(this)
        kb = KeyboardView(this, this, overlay)
        bar = CandidateBar(this) { pickCandidate(it) }
        bar.onTapAt = { x, y ->
            if (prefs.chaos) suggestionTap()
        }
        emoji = EmojiView(this, this, prefs)
        emoji.visibility = View.GONE
        val area = FrameLayout(this)
        area.addView(kb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        area.addView(emoji, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        clipPanel = ClipboardPanel(this, clips, { text ->
            currentInputConnection?.commitText(text, 1)
            showKeys()
            afterInput()
        }, { showKeys() })
        clipPanel.visibility = View.GONE
        area.addView(clipPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        gifPanel = GifPanel(this, prefs, { sendGif(it) }, { showKeys() })
        gifPanel.visibility = View.GONE
        area.addView(gifPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bar.onTool = { onTool(it) }
        gifPanel.onSearchTap = { startGifSearch(it) }
        gifBar = GifSearchBar(this)
        gifBar.visibility = View.GONE
        gifBar.onBack = { endGifSearch(); showGifs(gifPanel.query) }
        gifBar.onClear = {
            gifQuery?.setLength(0)
            gifBar.text = ""
        }
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(gifBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(area, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val r = KeyboardRoot(this, panel, overlay)
        root = r
        overlay.backdrop = { scale -> renderBackdrop(scale) }
        overlay.busy = { r.opening || kb.animatingLayout || kb.alpha < 1f }
        // the strip below the sheet follows the sheet's size
        r.addOnLayoutChangeListener { _, l, t, rr, b, ol, ot, orr, ob ->
            window?.window?.decorView?.invalidate()
            if (l != ol || t != ot || rr != orr || b != ob) scheduleReassert()
        }
        // draw the glass sheet behind the navigation bar too (no black band under the keys)
        if (Build.VERSION.SDK_INT >= 30) {
            window?.window?.let { w ->
                // without this flag the system paints a black "legacy" bar under the keyboard
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                w.isNavigationBarContrastEnforced = false
                w.setDecorFitsSystemWindows(false)
            }
            // the inset is known before the first layout, so the keyboard opens at its final
            // height (it used to open 1 nav-bar height too low and jump up on the first 123)
            try {
                val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
                r.bottomInset = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars()).bottom
            } catch (_: Exception) {
            }
            r.setOnApplyWindowInsetsListener { _, insets ->
                // the system's IME navigation bar reports itself as a caption bar
                val types = android.view.WindowInsets.Type.navigationBars() or android.view.WindowInsets.Type.captionBar()
                val b = insets.getInsets(types).bottom
                if (b != r.bottomInset) {
                    r.bottomInset = b
                    // a layout request during insets dispatch can be dropped: ask again afterwards
                    main.post {
                        r.requestLayout()
                        window?.window?.decorView?.requestLayout()
                    }
                }
                scheduleReassert()
                insets
            }
        }
        applyTheme()
        return r
    }

    /** What the current theme was built from: the theme is rebuilt only when this changes. */
    private var themeKey: String? = null
    private var themedRoot: View? = null

    private fun applyTheme() {
        val accent = if (prefs.sysAccent && Build.VERSION.SDK_INT >= 31) try {
            resources.getColor(android.R.color.system_accent1_100, null).toString() + "/" +
                    resources.getColor(android.R.color.system_accent2_700, null)
        } catch (_: Exception) {
            ""
        } else ""
        val key = listOf(
            prefs.theme, prefs.glassStyle, prefs.panelOpacity, prefs.keyOpacity, prefs.glass(), prefs.background,
            prefs.keyRadius, prefs.panelRadius, prefs.sysAccent, accent,
            resources.configuration.uiMode, resources.configuration.densityDpi, resources.configuration.fontScale,
        ).joinToString("|")
        // re-theming every panel on each field focus slowed the keyboard down: skip it when nothing changed
        if (key == themeKey && root != null && themedRoot === root) {
            theme?.let { styleNavBar(it) }
            return
        }
        val t = GlassTheme(this, prefs.theme, prefs.glassStyle, prefs.panelOpacity, prefs.keyOpacity, prefs.glass(), prefs.background, prefs.keyRadius.toFloat(), prefs.panelRadius.toFloat(), prefs.sysAccent)
        theme = t
        themeKey = key
        themedRoot = root
        if (root == null) return
        root?.theme = t
        kb.theme = t
        bar.theme = t
        emoji.theme = t
        clipPanel.theme = t
        gifPanel.theme = t
        gifBar.theme = t
        overlay.theme = t
        styleNavBar(t)
    }

    /**
     * Colour the system paints over the strip under the keys (gesture handle area).
     *
     * The keyboard window reaches the bottom of the screen and the sheet itself is drawn under the
     * gesture handle too (bottomInset), so the system paints nothing there: the strip is the same
     * glass as the sheet and follows its transparency setting. What shows through at low opacity
     * is whatever the app has behind it (many apps paint their own bar there, often black).
     * Only if the sheet could not reach under the handle the strip gets the sheet's colour with
     * the sheet's own transparency.
     */
    private fun navColor(t: GlassTheme): Int = when {
        (root?.bottomInset ?: 0) > 0 -> android.graphics.Color.TRANSPARENT
        prefs.navStyle == 2 -> t.panelBottom or 0xFF000000.toInt()
        else -> t.panelBottom
    }

    private var lastWindowDump = ""

    /** What the keyboard window looks like now (for the diagnostics in the settings). */
    private fun dumpWindow() {
        val w = window?.window ?: return
        val d = w.decorView
        val r = root ?: return
        val loc = IntArray(2)
        d.getLocationOnScreen(loc)
        val rl = IntArray(2)
        r.getLocationOnScreen(rl)
        val screenH = if (Build.VERSION.SDK_INT >= 30) (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).currentWindowMetrics.bounds.height() else resources.displayMetrics.heightPixels
        val sb = StringBuilder()
        sb.append("screen h=").append(screenH)
        sb.append(" decor y=").append(loc[1]).append(" h=").append(d.height)
        sb.append(" root y=").append(rl[1]).append(" h=").append(r.height).append(" inset=").append(r.bottomInset)
        @Suppress("DEPRECATION")
        sb.append(" navColor=").append(Integer.toHexString(w.navigationBarColor))
        sb.append(" flags=").append(Integer.toHexString(w.attributes.flags))
        if (Build.VERSION.SDK_INT >= 30) {
            val ins = d.rootWindowInsets
            if (ins != null) {
                val nb = android.view.WindowInsets.Type.navigationBars()
                val cb = android.view.WindowInsets.Type.captionBar()
                sb.append(" nav=").append(ins.getInsets(nb).bottom).append('/').append(ins.getInsetsIgnoringVisibility(nb).bottom)
                sb.append(" caption=").append(ins.getInsets(cb).bottom).append('/').append(ins.getInsetsIgnoringVisibility(cb).bottom)
                    .append(if (ins.isVisible(cb)) " visible" else " hidden")
            }
        }
        val g = d as? ViewGroup
        if (g != null) for (i in 0 until g.childCount) {
            val c = g.getChildAt(i)
            val bg = (c.background as? android.graphics.drawable.ColorDrawable)?.color?.let { Integer.toHexString(it) } ?: c.background?.javaClass?.simpleName ?: "-"
            sb.append(" | ").append(c.javaClass.simpleName).append(" y=").append(c.top).append(" h=").append(c.height)
                .append(if (c.visibility == View.VISIBLE) "" else " gone").append(" bg=").append(bg)
        }
        val s = sb.toString()
        if (s != lastWindowDump) {
            lastWindowDump = s
            DiagLog.add(this, "win", s)
        }
    }

    private var windowBgRadius = -1f

    private fun styleNavBar(t: GlassTheme) {
        val w = window?.window ?: return
        w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION")
        w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        if (Build.VERSION.SDK_INT >= 29) w.isNavigationBarContrastEnforced = false
        // transparent window: the rounded sheet and the app behind it decide what is seen
        // The background blur of the window takes its corner radius from the window background's
        // outline, so a transparent rounded shape keeps the blur inside the sheet's rounded corners
        // (otherwise the blurred square shows behind them).
        val radius = t.panelRadius
        if (windowBgRadius != radius || w.decorView.background !is android.graphics.drawable.GradientDrawable) {
            windowBgRadius = radius
            w.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.TRANSPARENT)
                cornerRadius = radius
            })
            applyWindowBlur(t, force = true)
        }
        // window nav colour + the system's keyboard bar view (black by default), kept every frame
        navGuard.attach(w, navColor(t))
        // Android 15+: hide the system-drawn IME navigation bar (its black background); the
        // keyboard paints that area itself.
        if (Build.VERSION.SDK_INT >= 35) try {
            w.insetsController?.hide(android.view.WindowInsets.Type.captionBar())
        } catch (_: Exception) {
        }
        applyWindowBlur(t, force = false)
        if (Build.VERSION.SDK_INT >= 30) {
            w.insetsController?.setSystemBarsAppearance(
                if (t.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        } else {
            @Suppress("DEPRECATION")
            val flags = w.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = if (t.dark) flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            else flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    /**
     * See-through sheet: blur whatever the app shows behind the keyboard (Android 12+), the same
     * with the glass effect switched off. The system can drop the blur when the window is laid
     * out again (it did on the 123 key), so [force] sets it anew instead of trusting the old value.
     */
    private fun applyWindowBlur(t: GlassTheme, force: Boolean) {
        if (Build.VERSION.SDK_INT < 31) return
        val w = window?.window ?: return
        try {
            val blur = if (t.panelAlpha < 0.98f) (t.params.blur * 3f * t.dp + (if (t.frosted) 24f * t.dp else 0f)).toInt() else 0
            if (force && blur > 0) w.setBackgroundBlurRadius(0)
            w.setBackgroundBlurRadius(blur)
        } catch (_: Exception) {
        }
    }

    private val reassertRunnable = Runnable { reassertWindow() }

    /** After anything that lays the keyboard window out again: same nav colour, same blur. */
    private fun scheduleReassert() {
        main.removeCallbacks(reassertRunnable)
        main.post(reassertRunnable)
        main.postDelayed(reassertRunnable, 180)
        main.postDelayed(reassertRunnable, 650)
    }

    private fun reassertWindow() {
        val t = theme ?: return
        if (root == null || !isInputViewShown) return
        window?.window?.let { navGuard.attach(it, navColor(t)) }
        applyWindowBlur(t, force = false)
    }

    /** The keyboard as it looks now (sheet + suggestions + keys) at [scale]: the picker's glass shows it. */
    private fun renderBackdrop(scale: Float): android.graphics.Bitmap? {
        val r = root ?: return null
        val t = theme ?: return null
        if (r.width == 0 || r.height == 0) return null
        val bmp = android.graphics.Bitmap.createBitmap(
            maxOf(1, (r.width * scale).toInt()), maxOf(1, (r.height * scale).toInt()), android.graphics.Bitmap.Config.ARGB_8888
        )
        val c = Canvas(bmp)
        c.scale(scale, scale)
        t.drawPanel(c, 0f, r.panel.top.toFloat(), r.width.toFloat(), r.height.toFloat())
        c.save()
        c.translate(r.panel.left.toFloat(), r.panel.top.toFloat())
        r.panel.draw(c)
        c.restore()
        return bmp
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onWindowShown() {
        super.onWindowShown()
        // re-apply every time the keyboard appears (the system may reset it in between)
        theme?.let { styleNavBar(it) }
        scheduleReassert()
        val r = root ?: return
        r.post { r.playOpen(prefs.openAnim, prefs.openMs) }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val r = root ?: return
        if (!isInputViewShown || r.height == 0) return
        val top = r.panel.top
        outInsets.contentTopInsets = top
        outInsets.visibleTopInsets = top
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        outInsets.touchableRegion.set(0, top, r.width, r.height)
    }

    // ------------------------------------------------------------------ editor setup

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        selStart = info.initialSelStart
        selEnd = info.initialSelEnd
        val langs = enabledLangs()
        if (lang !in langs) lang = langs[0]
        applyTheme()
        try {
            engine().setAggressiveness(prefs.acStrength)
        } catch (_: Exception) {
        }

        shadow.setLength(0)
        val type = info.inputType
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        numericLayout = when (cls) {
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_DATETIME -> LayoutKind.NUMBER
            InputType.TYPE_CLASS_PHONE -> LayoutKind.PHONE
            else -> null
        }
        field = if (cls == InputType.TYPE_CLASS_TEXT) when (variation) {
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> FieldKind.EMAIL
            InputType.TYPE_TEXT_VARIATION_URI -> FieldKind.URL
            else -> FieldKind.TEXT
        } else FieldKind.TEXT
        val password = (cls == InputType.TYPE_CLASS_TEXT && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
                (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        val textClass = cls == InputType.TYPE_CLASS_TEXT
        // Many apps (chats, social apps, browsers, search boxes) mark their fields "no suggestions"
        // or "filter" although people write real text there, so only passwords and e-mail
        // addresses are left alone; everything else gets suggestions and autocorrect.
        suggestionsActive = prefs.suggestions && textClass && !password && field != FieldKind.EMAIL
        correctionActive = prefs.autocorrect && suggestionsActive
        learning = prefs.learnWords && !password && (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) == 0
        capsAllowed = prefs.autoCaps && textClass && !password && field == FieldKind.TEXT &&
                variation != InputType.TYPE_TEXT_VARIATION_FILTER

        configureEnter(info)
        kb.showGlobe = false
        kb.showMic = false
        kb.previews = prefs.keyPreview
        kb.spaceCursor = prefs.spaceCursor
        kb.heightScale = prefs.keyHeight / 100f
        kb.stripDp = prefs.stripHeight.toFloat()
        kb.bottomGapDp = prefs.bottomGap.toFloat()
        kb.animations = prefs.animations
        overlay.animations = prefs.animations
        overlay.previewStyle = prefs.previewAnim
        overlay.popupStyle = prefs.popupAnim
        root?.navFill = prefs.navStyle
        overlay.popupGlass = prefs.popupGlass
        overlay.popupBlur = prefs.popupBlur / 100f
        bar.glassBlur = prefs.popupBlur / 100f
        overlay.previewGlass = prefs.previewGlass
        overlay.invalidateBackdrop()
        bar.animations = prefs.animations
        bar.style = prefs.suggAnim
        bar.toolbarEnabled = prefs.toolbar
        bar.toolGlass = prefs.toolGlass
        kb.pressStyle = prefs.pressAnim
        Anim.speed = prefs.animSpeed / 100f
        kb.locale = engine().locale
        kb.minRows = letterRows()
        kb.spaceLabel = ""
        emoji.hungarian = hu
        showKeys()
        shift = 0
        setLayout(numericLayout ?: LayoutKind.LETTERS)
        lastCorrection = null
        autoSpace = false
        cached = null
        bar.clear()
        main.removeCallbacks(refreshRunnable)
        main.post(refreshRunnable)
    }

    private fun configureEnter(info: EditorInfo) {
        val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
        val noAction = info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        enterAction = if (noAction) EditorInfo.IME_ACTION_NONE else action
        val label = when (enterAction) {
            EditorInfo.IME_ACTION_GO -> if (hu) "Ugrás" else "Go"
            EditorInfo.IME_ACTION_SEARCH -> if (hu) "Keresés" else "Search"
            EditorInfo.IME_ACTION_SEND -> if (hu) "Küldés" else "Send"
            EditorInfo.IME_ACTION_NEXT -> if (hu) "Tovább" else "Next"
            EditorInfo.IME_ACTION_DONE -> if (hu) "Kész" else "Done"
            EditorInfo.IME_ACTION_PREVIOUS -> if (hu) "Vissza" else "Back"
            else -> ""
        }
        if (label.isEmpty()) enterAction = EditorInfo.IME_ACTION_NONE
        kb.enterLabel = label
        // the return key keeps its normal look for every action (no blue highlight), only the label changes
        kb.enterAccent = false
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (::gifBar.isInitialized) endGifSearch()
        if (::kb.isInitialized) kb.cancelAll()
        main.removeCallbacks(saveRunnable)
        worker.execute { saveDicts() }
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        selStart = newSelStart
        selEnd = newSelEnd
        scheduleRefresh()
    }

    private fun scheduleRefresh() {
        main.removeCallbacks(refreshRunnable)
        main.post(refreshRunnable)
    }

    private fun setLayout(kind: LayoutKind) {
        layoutKind = kind
        val h = hu
        kb.layout = when (kind) {
            LayoutKind.LETTERS -> Layouts.letters(h, prefs.accentRow, field, prefs.numberRow, prefs.periodKey)
            LayoutKind.SYMBOLS -> Layouts.symbols(h, field, prefs.periodKey, letterRows() - 4, suggestedEmoji(), prefs.numberRow)
            LayoutKind.MORE -> Layouts.more(h, field, prefs.periodKey, letterRows() - 4, suggestedEmoji(), prefs.numberRow)
            LayoutKind.NUMBER -> {
                val t = currentInputEditorInfo?.inputType ?: 0
                Layouts.number(h, t and InputType.TYPE_NUMBER_FLAG_SIGNED != 0, t and InputType.TYPE_NUMBER_FLAG_DECIMAL != 0)
            }
            LayoutKind.PHONE -> Layouts.phone()
        }
        kb.shift = if (kind == LayoutKind.LETTERS) shift else 0
        overlay.invalidateBackdrop()
        scheduleReassert()
        if (kind == LayoutKind.LETTERS) updateShift()
    }

    /** Recently used emoji first, then popular ones (for the spare rows of the symbol pages). */
    private fun suggestedEmoji(): List<String> {
        val out = LinkedHashSet<String>()
        prefs.recentEmoji.split(" ").filter { it.isNotEmpty() }.forEach { out += it }
        "😂 ❤️ 😍 🥰 😊 👍 🙏 😭 🔥 😘 🤣 😅 😉 🥲 😎 🤔 🙌 👏 💪 🎉 ✨ 💯 😢 😡 🤗 😴 🙈 👌 💕 ✅".split(" ").forEach { out += it }
        return out.toList()
    }

    private fun letterRows() = Layouts.letters(hu, prefs.accentRow, field, prefs.numberRow, prefs.periodKey).rows.size

    private fun onTool(id: Int) {
        endGifSearch()
        // a tool whose panel is open switches back to the keys (like Gboard)
        if (id == bar.activeTool) {
            showKeys()
            return
        }
        when (id) {
            CandidateBar.TOOL_EMOJI -> onEmoji()
            CandidateBar.TOOL_GIF -> showGifs()
            CandidateBar.TOOL_CLIPBOARD -> showClipboard()
            CandidateBar.TOOL_HIDE -> requestHideSelf(0)
            else -> startActivity(android.content.Intent(this, SettingsActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun hidePanels() {
        emoji.visibility = View.GONE
        clipPanel.visibility = View.GONE
        if (gifPanel.visibility == View.VISIBLE) gifPanel.close()
        gifPanel.visibility = View.GONE
    }

    private fun fadeIn(v: View) {
        if (!prefs.animations) return
        v.alpha = 0f
        v.translationY = 14 * resources.displayMetrics.density
        v.animate().alpha(1f).translationY(0f).setDuration(Anim.ms(240f).toLong()).start()
    }

    private fun showGifs(query: String? = null) {
        val word = query ?: extractWord(textBefore())
        gifPanel.fixedHeight = if (kb.visibility == View.VISIBLE) kb.height else maxOf(kb.height, emoji.height, clipPanel.height)
        gifPanel.hungarian = hu
        hidePanels()
        kb.visibility = View.GONE
        gifPanel.visibility = View.VISIBLE
        gifPanel.open(word)
        gifPanel.requestLayout()
        bar.activeTool = CandidateBar.TOOL_GIF
        fadeIn(gifPanel)
    }

    /** Sends a GIF as a real image where the app accepts one, otherwise as a link. */
    private fun sendGif(item: GifItem) {
        val ic = currentInputConnection ?: return
        val mimes = if (Build.VERSION.SDK_INT >= 25) currentInputEditorInfo?.contentMimeTypes else null
        val accepts = mimes?.any { android.content.ClipDescription.compareMimeTypes("image/gif", it) } == true
        if (!accepts || Build.VERSION.SDK_INT < 25) {
            ic.commitText(item.full + " ", 1)
            return
        }
        Toast.makeText(this, if (hu) "GIF küldése…" else "Sending GIF…", Toast.LENGTH_SHORT).show()
        worker.execute {
            val name = "gif_" + item.id.filter { it.isLetterOrDigit() }.take(40).ifEmpty { "x" } + ".gif"
            val ok = try {
                val bytes = GifApi.download(item.full)
                java.io.File(GifProvider.dir(this), name).writeBytes(bytes)
                true
            } catch (_: Exception) {
                false
            }
            main.post {
                val conn = currentInputConnection ?: return@post
                if (!ok) {
                    conn.commitText(item.full + " ", 1)
                    return@post
                }
                val info = android.view.inputmethod.InputContentInfo(
                    GifProvider.uriFor(name),
                    android.content.ClipDescription(item.title.ifEmpty { "GIF" }, arrayOf("image/gif")),
                    android.net.Uri.parse(item.page),
                )
                val sent = try {
                    conn.commitContent(info, android.view.inputmethod.InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null)
                } catch (_: Exception) {
                    false
                }
                if (!sent) conn.commitText(item.full + " ", 1)
            }
        }
    }

    private fun showClipboard() {
        captureClip()
        clipPanel.fixedHeight = kb.height
        clipPanel.hungarian = hu
        clipPanel.refresh()
        hidePanels()
        kb.visibility = View.GONE
        clipPanel.visibility = View.VISIBLE
        clipPanel.requestLayout()
        bar.activeTool = CandidateBar.TOOL_CLIPBOARD
        fadeIn(clipPanel)
    }

    // ------------------------------------------------------------------ GIF search

    /** Search field tapped: the letter keys type into the search bar above them. */
    private fun startGifSearch(current: String) {
        gifQuery = StringBuilder(current)
        hidePanels()
        bar.activeTool = -1
        bar.visibility = View.GONE
        gifBar.hungarian = hu
        gifBar.text = current
        gifBar.visibility = View.VISIBLE
        if (layoutKind != LayoutKind.LETTERS) setLayout(LayoutKind.LETTERS)
        shift = 0
        kb.shift = 0
        kb.visibility = View.VISIBLE
        fadeIn(kb)
    }

    private fun gifType(text: String) {
        val q = gifQuery ?: return
        if (q.length >= 60) return
        q.append(text)
        gifBar.text = q.toString()
        if (layoutKind != LayoutKind.LETTERS && (text == " " || text == "'")) setLayout(LayoutKind.LETTERS)
        if (shift == 1 && layoutKind == LayoutKind.LETTERS) {
            shift = 0
            kb.shift = 0
        }
    }

    private fun runGifSearch() {
        val q = gifQuery?.toString()?.trim() ?: return
        endGifSearch()
        showGifs(q)
    }

    private fun endGifSearch() {
        if (gifQuery == null) return
        gifQuery = null
        gifBar.visibility = View.GONE
        bar.visibility = View.VISIBLE
        if (layoutKind == LayoutKind.LETTERS) updateShift()
    }

    private fun showKeys() {
        endGifSearch()
        val wasEmoji = emoji.visibility == View.VISIBLE || clipPanel.visibility == View.VISIBLE || gifPanel.visibility == View.VISIBLE
        hidePanels()
        bar.activeTool = -1
        kb.visibility = View.VISIBLE
        if (wasEmoji && prefs.animations) {
            kb.alpha = 0f
            kb.translationY = 10 * resources.displayMetrics.density
            kb.animate().alpha(1f).translationY(0f).setDuration(Anim.ms(220f).toLong()).start()
        }
    }

    // ------------------------------------------------------------------ text helpers

    private fun textBefore(n: Int = 64): String {
        val t = currentInputConnection?.getTextBeforeCursor(n, 0)
        if (t != null) return t.toString()
        // some apps don't report their text: fall back to what this keyboard typed there
        return if (shadow.length <= n) shadow.toString() else shadow.substring(shadow.length - n)
    }

    /** What this keyboard typed into the current field (used only when the app hides its text). */
    private val shadow = StringBuilder()

    private fun shadowEdit(delete: Int, add: String) {
        shadow.setLength(maxOf(0, shadow.length - delete))
        shadow.append(add)
        if (shadow.length > 256) shadow.delete(0, shadow.length - 128)
    }

    private fun isWordChar(c: Char) = c.isLetterOrDigit()

    /** The word right before the cursor (letters/digits, with inner ' and - ). */
    private fun extractWord(before: String): String {
        var i = before.length
        while (i > 0) {
            val c = before[i - 1]
            if (isWordChar(c)) i--
            else if ((c == '\'' || c == '’' || c == '-') && i < before.length && i >= 2 && isWordChar(before[i - 2])) i--
            else break
        }
        return before.substring(i)
    }

    private fun sentenceStart(beforeWord: String): Boolean {
        val t = beforeWord.trimEnd()
        if (t.isEmpty()) return true
        val u = t.trimEnd('"', '”', '“', '\'', '’', ')', '»')
        if (u.isEmpty()) return true
        return u.last() in ".!?…" || beforeWord.endsWith("\n") || t.endsWith("\n")
    }

    /** Previous word in lower case, or null at the start of a sentence. */
    private fun prevWord(beforeWord: String): String? {
        if (sentenceStart(beforeWord)) return null
        val t = beforeWord.trimEnd()
        if (t.isEmpty() || !isWordChar(t.last())) return null
        return extractWord(t).lowercase(engine().locale).ifEmpty { null }
    }

    /** In an address bar: a query is being typed, not a web address. */
    private fun looksLikeSearch(beforeWord: String): Boolean {
        val tail = beforeWord.takeLastWhile { !it.isWhitespace() }
        return tail.none { it == '.' || it == '/' || it == ':' || it == '@' }
    }

    private fun correctionAllowed(word: String, beforeWord: String): Boolean {
        if (!correctionActive) return false
        if (word.length > 1 && word.all { !it.isLetter() || it.isUpperCase() }) return false // acronyms
        if (word[0].isUpperCase() && !sentenceStart(beforeWord) && shift != 2) {
            // a capitalised word inside a sentence is probably a name: fix only known words
            return engine().freq(word.lowercase(engine().locale)) > 0
        }
        return true
    }

    private fun graphemeLength(s: String): Int {
        if (s.isEmpty()) return 0
        val bi = BreakIterator.getCharacterInstance()
        bi.setText(s)
        val start = bi.preceding(s.length)
        return if (start == BreakIterator.DONE) 1 else s.length - start
    }

    // ------------------------------------------------------------------ suggestions

    /** Drops whatever suggestion work is still queued, so its result is not shown. */
    private fun cancelPending() {
        analyzeSeq++
        pendingKey = null
    }

    /** Starts suggestion work for [key], or returns -1 when the same work is already queued. */
    private fun queueSeq(key: String): Int {
        if (pendingSeq == analyzeSeq && pendingKey == key) return -1
        val seq = ++analyzeSeq
        pendingKey = key
        pendingSeq = seq
        return seq
    }

    private fun updateSuggestions(textBeforeCursor: Lazy<String>? = null) {
        if (!::bar.isInitialized) return
        if (!suggestionsActive || layoutKind == LayoutKind.NUMBER || layoutKind == LayoutKind.PHONE) {
            cancelPending(); bar.clear(); return
        }
        val ic = currentInputConnection ?: return
        // the selection is known from onUpdateSelection; ask the app only when it is not
        val selected = if (selStart >= 0 && selEnd >= 0) selStart != selEnd else !ic.getSelectedText(0).isNullOrEmpty()
        if (selected) {
            cancelPending(); bar.clear(); return
        }
        val before = textBeforeCursor?.value ?: textBefore()
        val word = extractWord(before)
        val beforeWord = before.substring(0, before.length - word.length)
        val prev = prevWord(beforeWord)
        val eng = engine()
        if (word.isEmpty()) {
            cached = null
            if (before.isNotEmpty() && !before.last().isWhitespace() && !sentenceStart(before)) {
                cancelPending(); bar.clear(); return
            }
            val start = sentenceStart(beforeWord)
            val seq = queueSeq("p|$prev|$start")
            if (seq < 0) return
            worker.execute {
                // only what was learned from you: otherwise the toolbar stays
                val p = eng.predict(prev, start, 3, false)
                main.post {
                    if (seq == analyzeSeq) {
                        pendingKey = null
                        bar.set(p.map { Candidate(it) })
                    }
                }
            }
            return
        }
        val allow = correctionAllowed(word, beforeWord)
        val c = cached
        if (c != null && c.word == word && c.prev == prev && c.allow == allow) {
            // the same word again (e.g. the selection update right after a key): nothing new to work out
            cancelPending()
            showResult(word, c.result)
            return
        }
        val seq = queueSeq("a|$word|$prev|$allow")
        if (seq < 0) return
        worker.execute {
            // typing fast: a newer letter already queued its own analysis, skip this one
            if (seq != analyzeSeq) return@execute
            val r = try {
                eng.analyze(word, prev, allow)
            } catch (_: Exception) {
                null
            }
            main.post {
                if (seq == analyzeSeq) pendingKey = null
                if (seq == analyzeSeq && r != null) {
                    cached = Analysis(word, prev, allow, r)
                    showResult(word, r)
                }
            }
        }
    }

    private fun showResult(word: String, r: Engine.Result) {
        val quoted = if (hu) "„$word”" else "“$word”"
        val others = r.suggestions.filter { it != word && it != r.correction }
        val slots = ArrayList<Candidate?>()
        slots += Candidate(word, quoted, literal = true)
        if (r.correction != null) {
            slots += Candidate(r.correction!!, highlight = true)
            slots += others.firstOrNull()?.let { Candidate(it) }
        } else {
            slots += others.getOrNull(0)?.let { Candidate(it) }
            slots += others.getOrNull(1)?.let { Candidate(it) }
        }
        if (prefs.emojiSuggestions) {
            val e = EmojiHints.forWord(r.correction ?: word, hu) ?: slots[1]?.let { EmojiHints.forWord(it.text, hu) }
            if (e != null) slots[2] = Candidate(e)
        }
        bar.set(slots)
    }

    private fun pickCandidate(c: Candidate) {
        val ic = currentInputConnection ?: return
        val before = textBefore()
        val word = extractWord(before)
        val beforeWord = before.substring(0, before.length - word.length)
        val prev = prevWord(beforeWord)
        val after = ic.getTextAfterCursor(1, 0)
        val needSpace = after.isNullOrEmpty() || !after[0].isWhitespace()
        ic.beginBatchEdit()
        if (word.isNotEmpty()) ic.deleteSurroundingText(word.length, 0)
        ic.commitText(c.text + if (needSpace) " " else "", 1)
        ic.endBatchEdit()
        if (learning) {
            val eng = engine()
            val loc = eng.locale
            worker.execute {
                if (c.literal) eng.learnRejected(c.text.lowercase(loc))
                val last = c.text.substringAfterLast(' ')
                if (last.any { it.isLetter() }) eng.learn(prev, last.lowercase(loc), false)
            }
            scheduleSave()
        }
        lastCorrection = null
        autoSpace = needSpace
        lastSpaceAt = 0
        cached = null
        afterInput()
    }

    private fun scheduleSave() {
        main.removeCallbacks(saveRunnable)
        main.postDelayed(saveRunnable, 8000)
    }

    // ------------------------------------------------------------------ typing

    private fun afterInput() {
        scheduleRefresh()
    }

    /** Applies autocorrect to the word before the cursor (if needed) and types [sep] after it. */
    private fun commitWithCorrection(sep: String) {
        val ic = currentInputConnection ?: return
        val before = textBefore()
        val word = extractWord(before)
        val beforeWord = before.substring(0, before.length - word.length)
        val prev = prevWord(beforeWord)
        if (word.isEmpty() || !correctionActive) {
            finishCommit(ic, word, prev, null, sep)
            return
        }
        val allow = correctionAllowed(word, beforeWord) && (field != FieldKind.URL || (sep == " " && looksLikeSearch(beforeWord)))
        val c = cached
        if (c != null && c.word == word && c.prev == prev && c.allow == allow) {
            // the analysis of the word is ready: correct at once
            val cor = c.result.correction
            finishCommit(ic, word, prev, if (allow && cor != null && cor != word) cor else null, sep)
            return
        }
        // Not analysed yet (fast typing): the separator goes in right away, so the keyboard never
        // waits; the word is checked in the background and swapped a moment later if it is still
        // there, unchanged, right before the cursor.
        finishCommit(ic, word, prev, null, sep, learn = false)
        val eng = engine()
        val seq = ++analyzeSeq
        worker.execute {
            val r = try {
                eng.analyze(word, prev, allow)
            } catch (_: Exception) {
                null
            }
            val cor = r?.correction
            val corrected = if (allow && cor != null && cor != word) cor else null
            main.post { applyLate(word, prev, corrected, sep, seq, 0) }
        }
    }

    /**
     * Swaps a word that was analysed after its separator went in. Some apps report their text a
     * little late, so a missing match is retried briefly before giving up.
     */
    private fun applyLate(word: String, prev: String?, corrected: String?, sep: String, seq: Int, attempt: Int) {
        val ic2 = currentInputConnection
        if (corrected == null || ic2 == null) {
            learnCommitted(word, prev, null); return
        }
        val tb = textBefore(word.length + sep.length + 1)
        val ok = tb.endsWith(word + sep) &&
                (tb.length == word.length + sep.length || !tb[tb.length - word.length - sep.length - 1].isLetterOrDigit())
        if (!ok) {
            if (attempt < 3) main.postDelayed({ applyLate(word, prev, corrected, sep, seq, attempt + 1) }, 40)
            else learnCommitted(word, prev, null)
            return
        }
        ic2.beginBatchEdit()
        ic2.deleteSurroundingText(word.length + sep.length, 0)
        ic2.commitText(corrected + sep, 1)
        ic2.endBatchEdit()
        shadowEdit(word.length + sep.length, corrected + sep)
        lastCorrection = Correction(word, corrected, sep)
        learnCommitted(word, prev, corrected)
        updateSuggestions()
    }

    private fun finishCommit(ic: android.view.inputmethod.InputConnection, word: String, prev: String?, corrected: String?, sep: String, learn: Boolean = true) {
        ic.beginBatchEdit()
        if (corrected != null) {
            ic.deleteSurroundingText(word.length, 0)
            ic.commitText(corrected + sep, 1)
            shadowEdit(word.length, corrected + sep)
            lastCorrection = Correction(word, corrected, sep)
        } else {
            if (sep.isNotEmpty()) ic.commitText(sep, 1)
            shadowEdit(0, sep)
            lastCorrection = null
        }
        ic.endBatchEdit()
        if (learn && word.isNotEmpty()) learnCommitted(word, prev, corrected)
        cached = null
    }

    /** Teaches the engine what was finally written (in the background). */
    private fun learnCommitted(word: String, prev: String?, corrected: String?) {
        if (!learning || !suggestionsActive) return
        val eng = engine()
        val loc = eng.locale
        val final = corrected ?: word
        worker.execute {
            val parts = final.split(' ')
            var p = prev
            for (part in parts) {
                val lw = part.lowercase(loc)
                eng.learn(p, lw, corrected != null)
                p = lw
            }
        }
        scheduleSave()
    }

    private fun isSeparator(c: Char) = c in " .,!?;:)]}\"”»…\n"

    private fun smartQuote(before: String): String {
        val open = before.isEmpty() || before.last().isWhitespace() || before.last() in "([{„“«"
        return if (hu) (if (open) "„" else "”") else (if (open) "“" else "”")
    }

    override fun onText(text: String) {
        if (gifQuery != null) {
            gifType(text)
            return
        }
        val ic = currentInputConnection ?: return
        if (text.length == 1 && isSeparator(text[0])) {
            var t = text
            if (t == "\"" && prefs.smartQuotes && field == FieldKind.TEXT && suggestionsActive) t = smartQuote(textBefore(1))
            if (autoSpace && t[0] in ".,!?;:)”»…") {
                // "word |" + "." → "word." (the space came from a suggestion tap)
                if (textBefore(1) == " ") ic.deleteSurroundingText(1, 0)
            }
            autoSpace = false
            commitWithCorrection(t)
        } else {
            autoSpace = false
            ic.commitText(text, 1)
            shadowEdit(0, text)
            lastCorrection = null
            if (text.isNotEmpty() && text.codePointAt(0) >= 0x2600 && Character.getType(text.codePointAt(0)) == Character.OTHER_SYMBOL.toInt()) {
                emoji.addRecent(text)
            }
        }
        if (layoutKind == LayoutKind.SYMBOLS || layoutKind == LayoutKind.MORE) {
            if (text == "'" || text == "’") setLayout(LayoutKind.LETTERS)
        }
        if (shift == 1 && layoutKind == LayoutKind.LETTERS) {
            shift = 0
            kb.shift = 0
        }
        afterInput()
    }

    override fun onSpace() {
        if (gifQuery != null) {
            gifType(" ")
            return
        }
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        val before = textBefore(2)
        if (prefs.doubleSpacePeriod && field == FieldKind.TEXT && now - lastSpaceAt < 650 && before.length == 2 &&
            before[1] == ' ' && (before[0].isLetterOrDigit() || before[0] in ")\"”’'»")
        ) {
            ic.beginBatchEdit()
            ic.deleteSurroundingText(1, 0)
            ic.commitText(". ", 1)
            ic.endBatchEdit()
            lastSpaceAt = 0
            lastCorrection = null
        } else {
            autoSpace = false
            commitWithCorrection(" ")
            lastSpaceAt = now
        }
        if (layoutKind == LayoutKind.SYMBOLS || layoutKind == LayoutKind.MORE) setLayout(LayoutKind.LETTERS)
        afterInput()
    }

    override fun onEnter() {
        if (gifQuery != null) {
            runGifSearch()
            return
        }
        val ic = currentInputConnection ?: return
        autoSpace = false
        if (enterAction != EditorInfo.IME_ACTION_NONE) {
            commitWithCorrection("")
            ic.performEditorAction(enterAction)
        } else {
            commitWithCorrection("")
            sendKeyChar('\n')
        }
        afterInput()
    }

    override fun onDelete(repeat: Int) {
        val q = gifQuery
        if (q != null) {
            if (q.isNotEmpty()) {
                if (repeat > 18) q.setLength(0) else q.setLength(q.length - 1)
                gifBar.text = q.toString()
            }
            return
        }
        val ic = currentInputConnection ?: return
        cached = null
        autoSpace = false
        shadowEdit(1, "")
        val lc = lastCorrection
        if (repeat == 0 && lc != null && prefs.undoCorrection) {
            val tail = lc.corrected + lc.sep
            if (textBefore(tail.length) == tail) {
                // undo the autocorrection and trust the typed word from now on
                ic.beginBatchEdit()
                ic.deleteSurroundingText(tail.length, 0)
                ic.commitText(lc.original, 1)
                ic.endBatchEdit()
                lastCorrection = null
                if (learning) {
                    val eng = engine()
                    val w = lc.original.lowercase(eng.locale)
                    worker.execute { eng.learnRejected(w) }
                    scheduleSave()
                }
                afterInput()
                return
            }
        }
        lastCorrection = null
        val sel = ic.getSelectedText(0)
        if (!sel.isNullOrEmpty()) {
            ic.commitText("", 1)
            afterInput()
            return
        }
        if (repeat > 18) {
            // held long: delete whole words
            val before = textBefore(64)
            if (before.isEmpty()) {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            } else {
                var n = before.length
                while (n > 0 && before[n - 1].isWhitespace()) n--
                val w = extractWord(before.substring(0, n))
                n -= if (w.isNotEmpty()) w.length else 1
                ic.deleteSurroundingText(maxOf(1, before.length - maxOf(0, n)), 0)
            }
        } else {
            val before = textBefore(16)
            if (before.isEmpty()) sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            else ic.deleteSurroundingText(graphemeLength(before), 0)
        }
        afterInput()
    }

    override fun onDeleteUp() {}

    // ------------------------------------------------------------------ shift & layouts

    private fun updateShift(textBeforeCursor: Lazy<String>? = null) {
        if (!::kb.isInitialized || layoutKind != LayoutKind.LETTERS || shift == 2 || gifQuery != null) return
        shift = if (shouldCap(textBeforeCursor)) 1 else 0
        kb.shift = shift
    }

    private fun shouldCap(textBeforeCursor: Lazy<String>? = null): Boolean {
        val ei = currentInputEditorInfo ?: return false
        val t = ei.inputType
        if (t and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
        if (t and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS != 0) return true
        val before = textBeforeCursor?.value?.takeLast(32) ?: textBefore(32)
        if (t and InputType.TYPE_TEXT_FLAG_CAP_WORDS != 0) return before.isEmpty() || before.last().isWhitespace()
        if (!capsAllowed) return false
        if (before.isNotEmpty() && !before.last().isWhitespace()) return false
        return sentenceStart(before)
    }

    override fun onShiftTap() {
        val now = SystemClock.uptimeMillis()
        shift = when {
            now - lastShiftTap < 330 -> 2
            shift == 0 -> 1
            else -> 0
        }
        lastShiftTap = now
        kb.shift = shift
    }

    override fun onShiftChordEnd() {
        if (shift != 2) {
            shift = 0
            kb.shift = 0
        }
    }

    override fun onLayout(kind: LayoutKind) {
        setLayout(kind)
    }

    override fun onEmoji() {
        endGifSearch()
        if (kb.height > 0) emoji.fixedHeight = kb.height
        hidePanels()
        bar.activeTool = CandidateBar.TOOL_EMOJI
        emoji.hungarian = hu
        emoji.refresh()
        kb.visibility = View.GONE
        emoji.visibility = View.VISIBLE
        emoji.requestLayout()
        if (prefs.animations) {
            emoji.alpha = 0f
            emoji.translationY = 14 * resources.displayMetrics.density
            emoji.animate().alpha(1f).translationY(0f).setDuration(Anim.ms(240f).toLong()).start()
        }
    }

    override fun onGlobe() {
        val langs = enabledLangs()
        if (langs.size < 2) return
        lang = langs[(langs.indexOf(lang) + 1) % langs.size]
        prefs.language = lang
        kb.locale = engine().locale
        kb.minRows = letterRows()
        currentInputEditorInfo?.let { configureEnter(it) }
        emoji.hungarian = hu
        setLayout(LayoutKind.LETTERS)
        kb.spaceLabel = if (hu) "Magyar" else "English"
        main.removeCallbacks(restoreSpaceLabel)
        main.postDelayed(restoreSpaceLabel, 1300)
        cached = null
        scheduleRefresh()
    }

    override fun onGlobeLong() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
    }

    override fun onMic() {}


    override fun onCursor(dx: Int, dy: Int) {
        val ic = currentInputConnection ?: return
        lastCorrection = null
        val kx = if (dx < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(kotlin.math.abs(dx)) { sendDownUpKeyEvents(kx) }
        val ky = if (dy < 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
        repeat(kotlin.math.abs(dy)) { sendDownUpKeyEvents(ky) }
        if (dx != 0 || dy != 0) feedbackTick()
        ic.hashCode()
    }

    override fun onCursorModeEnd() {
        scheduleRefresh()
    }

    // ------------------------------------------------------------------ emoji panel

    override fun onEmojiPicked(e: String) {
        val ic = currentInputConnection ?: return
        autoSpace = false
        lastCorrection = null
        ic.commitText(e, 1)
        afterInput()
    }

    override fun onEmojiBack() = showKeys()

    override fun onEmojiDelete(repeat: Int) = onDelete(if (repeat > 0) 1 else 0)

    override fun feedbackLight() = feedbackTick()

    // ------------------------------------------------------------------ feedback

    /** A single crisp haptic tap when a suggestion is chosen. */
    private fun suggestionTap() {
        val v = vibrator ?: return
        if (prefs.haptics == 0) return
        try {
            if (Build.VERSION.SDK_INT >= 29) v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            else v.vibrate(VibrationEffect.createOneShot(14, 140))
        } catch (_: Exception) {
        }
    }

    private fun feedbackTick() {
        val v = vibrator ?: return
        if (prefs.haptics == 0) return
        try {
            if (Build.VERSION.SDK_INT >= 29) v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
            else v.vibrate(VibrationEffect.createOneShot(8, 60))
        } catch (_: Exception) {
        }
    }

    override fun feedback(key: Key) {
        val v = vibrator
        val h = prefs.haptics
        if (v != null && h > 0) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    v.vibrate(VibrationEffect.createPredefined(if (h == 2) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_TICK))
                } else {
                    v.vibrate(VibrationEffect.createOneShot(if (h == 2) 18 else 9, if (h == 2) 160 else 80))
                }
            } catch (_: Exception) {
            }
        }
        if (prefs.sound) {
            audio?.playSoundEffect(
                when (key.type) {
                    KeyType.DELETE -> AudioManager.FX_KEYPRESS_DELETE
                    KeyType.SPACE -> AudioManager.FX_KEYPRESS_SPACEBAR
                    KeyType.ENTER -> AudioManager.FX_KEYPRESS_RETURN
                    else -> AudioManager.FX_KEYPRESS_STANDARD
                }, 0.35f
            )
        }
    }
}
