package viritualisres.phonevr

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import kotlin.math.hypot
import kotlin.math.roundToInt

// =============================================================================================
// Layout data. A layout is just "button id -> region of the screen" (fractions 0..1), so layouts
// can be exported / imported later (it is plain data). Mixing is free: any layout can be sent with
// any packet format (ControllerSender.packetFormat).
// =============================================================================================

data class LayoutRegion(
    val startPct: Pair<Float, Float>,
    val endPct: Pair<Float, Float>,
    val isToggle: Boolean = false,
    val centered: Boolean = false
)

// ---- what each on screen control is and which ControllerState value it writes

sealed class ControlSpec(val id: String, val label: String, val defX: Float, val defY: Float)

class ButtonSpec(
    id: String,
    label: String,
    defX: Float,
    defY: Float,
    val defToggle: Boolean = false,
    val isActive: (ControllerState) -> Boolean,
    val set: (ControllerState, Boolean) -> Unit,
    /** Analog buttons only: how far it is pressed, 0..1 (the virtual button glows by this). */
    val getAnalog: ((ControllerState) -> Double)? = null,
    /** Analog buttons only: press it by an amount 0..1 (gamepad sticks / triggers use this). */
    val setAnalog: ((ControllerState, Double) -> Unit)? = null
) : ControlSpec(id, label, defX, defY)

class JoystickSpec(id: String, val set: (ControllerState, Double, Double) -> Unit) :
    ControlSpec(id, "", 0f, 0f)

class TouchpadSpec(id: String, val set: (ControllerState, Double, Double) -> Unit) :
    ControlSpec(id, "TOUCHPAD", 0f, 0f)

object ControllerLayouts {

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(ControllerPrefs.FILE, Context.MODE_PRIVATE)

    /**
     * How far the grip is pressed, 0..1. ControllerState.grip is only on / off, so the amount lives
     * here (it drives the glow); the state gets grip = amount >= 0.5.
     */
    @Volatile var gripLevel = 0.0
    // ---- reset glow: Reset is a one-shot function, so it gets its own "pressed" state
    @Volatile var resetHeld = false
    @Volatile private var resetGlowUntil = 0L
    private val uiHandler = Handler(Looper.getMainLooper())

    val resetActive: Boolean
        get() = resetHeld || SystemClock.uptimeMillis() < resetGlowUntil

    /** Lights the Reset button for at least [ms], then redraws it back to gray. */
    fun flashReset(ms: Long = 200L) {
        resetGlowUntil = SystemClock.uptimeMillis() + ms
        KeyBindings.onStateChanged?.invoke()
        uiHandler.postDelayed({ KeyBindings.onStateChanged?.invoke() }, ms + 20)
    }
    /** Every control, in drawing order (later ones are on top). */
    val specs: List<ControlSpec> =
        listOf(
            ButtonSpec("a", "A", 50f, 100f, isActive = { it.a }, set = { s, v -> s.a = v }),
            ButtonSpec("b", "B", 150f, 100f, isActive = { it.b }, set = { s, v -> s.b = v }),
            ButtonSpec(
                "system",
                "SYS",
                250f,
                100f,
                isActive = { it.system },
                set = { s, v -> s.system = v }),
            ButtonSpec(
                "grip(hold)",
                "GRIP\nHOLD",
                250f,
                100f,
                isActive = { it.grip },
                set = { s, v ->
                    s.grip = v
                    gripLevel = if (v) 1.0 else 0.0
                },
                getAnalog = { s -> if (!s.grip && gripLevel >= 0.5) 0.0 else gripLevel },
                setAnalog = { s, v ->
                    gripLevel = v
                    s.grip = v >= 0.5
                }),
            ButtonSpec(
                "grip(toggle)",
                "GRIP\nTOGGLE",
                250f,
                100f,
                defToggle = true,
                isActive = { it.grip },
                set = { s, v ->
                    s.grip = v
                    gripLevel = if (v) 1.0 else 0.0
                },
                getAnalog = { s -> if (!s.grip && gripLevel >= 0.5) 0.0 else gripLevel },
                setAnalog = { s, v ->
                    gripLevel = v
                    s.grip = v >= 0.5
                }),
            ButtonSpec(
                "trigger",
                "TRIGGER",
                250f,
                100f,
                isActive = { it.trigger != 0.0 },
                set = { s, v -> s.trigger = if (v) 1.0 else 0.0 },
                getAnalog = { it.trigger },
                setAnalog = { s, v -> s.trigger = v }),
            JoystickSpec("joystick") { s, x, y ->
                s.joyX = x
                s.joyY = y
            },
            ButtonSpec(
                "joystick_btn(hold)",
                "JOY BTN\nHOLD",
                50f,
                100f,
                isActive = { it.joyBtn },
                set = { s, v -> s.joyBtn = v }),
            ButtonSpec(
                "joystick_btn(toggle)",
                "JOY BTN\nTOGGLE",
                150f,
                100f,
                defToggle = true,
                isActive = { it.joyBtn },
                set = { s, v -> s.joyBtn = v }),
            TouchpadSpec("touchpad") { s, x, y ->
                s.touchX = x
                s.touchY = y
            },
            ButtonSpec(
                "touchpad_btn",
                "TOUCH BTN",
                250f,
                100f,
                isActive = { it.touchForce != 0.0 },
                set = { s, v -> s.touchForce = if (v) 1.0 else 0.0 }),
            ButtonSpec(
                "reset",
                "RESET",
                200f,
                200f,
                isActive = { resetActive },
                set = { _, v ->
                    resetHeld = v
                    if (v) {
                        ControllerSender.reset()
                        flashReset()
                    }
                }),
            ButtonSpec(
                "pinky",
                "PINKY",
                250f,
                100f,
                isActive = { it.pinky != 0.0 },
                set = { s, v -> s.pinky = if (v) 1.0 else 0.0 },
                getAnalog = { it.pinky },
                setAnalog = { s, v -> s.pinky = v }),
            ButtonSpec(
                "ring",
                "RING",
                250f,
                100f,
                isActive = { it.ring != 0.0 },
                set = { s, v -> s.ring = if (v) 1.0 else 0.0 },
                getAnalog = { it.ring },
                setAnalog = { s, v -> s.ring = v }),
            ButtonSpec(
                "middle",
                "MIDDLE",
                250f,
                100f,
                isActive = { it.middle != 0.0 },
                set = { s, v -> s.middle = if (v) 1.0 else 0.0 },
                getAnalog = { it.middle },
                setAnalog = { s, v -> s.middle = v }),
            ButtonSpec(
                "select",
                "SELECT",
                50f,
                200f,
                isActive = { it.select },
                set = { s, v -> s.select = v }),
            ButtonSpec(
                "bumper",
                "BUMPER",
                150f,
                200f,
                isActive = { it.bumper },
                set = { s, v -> s.bumper = v }),
            ButtonSpec(
                "y_up", "Y/UP", 50f, 300f, isActive = { it.yUp }, set = { s, v -> s.yUp = v }),
            ButtonSpec(
                "a_down",
                "A/DOWN",
                150f,
                300f,
                isActive = { it.aDown },
                set = { s, v -> s.aDown = v }),
            ButtonSpec(
                "x_left",
                "X/LEFT",
                250f,
                300f,
                isActive = { it.xLeft },
                set = { s, v -> s.xLeft = v }),
            ButtonSpec(
                "b_right",
                "B/RIGHT",
                350f,
                300f,
                isActive = { it.bRight },
                set = { s, v -> s.bRight = v }))

    // ---- built in layouts (hard coded for now)

    private val REGION_TRIGGER = LayoutRegion(0.0f to 0.1f, 0.9f to 0.3f)
    private val REGION_RESET = LayoutRegion(0.9f to 0.1f, 1.0f to 0.2f)
    private val REGION_SYSTEM = LayoutRegion(0.9f to 0.2f, 1.0f to 0.3f)
    private val REGION_GRIP_HOLD = LayoutRegion(0.4f to 0.7f, 0.8f to 1.0f)
    private val REGION_GRIP_TOGGLE = LayoutRegion(0.0f to 0.7f, 0.4f to 1.0f, isToggle = true)

    val presets: Map<String, Map<String, LayoutRegion>> =
        mapOf(
            "none" to mapOf<String, LayoutRegion>(),
            "compact" to
                mapOf(
                    "a" to LayoutRegion(0.0f to 0.3f, 0.3f to 0.5f),
                    "b" to LayoutRegion(0.0f to 0.5f, 0.3f to 0.7f),
                    "system" to LayoutRegion(0.0f to 0.0f, 0.0f to 0.2f),
                    "grip(hold)" to LayoutRegion(0.0f to 0.0f, 0.0f to 0.0f),
                    "grip(toggle)" to LayoutRegion(0.0f to 0.0f, 0.0f to 0.0f),
                    "trigger" to LayoutRegion(0.0f to 0.0f, 0.0f to 0.0f),
                    "joystick" to LayoutRegion(0.5f to 0.3f, 1.0f to 1.0f),
                    "joystick_btn(toggle)" to
                        LayoutRegion(0.0f to 0.0f, 0.0f to 0.0f, isToggle = true),
                    "joystick_btn(hold)" to LayoutRegion(0.0f to 0.0f, 0.0f to 0.0f),
                    "reset" to LayoutRegion(0.0f to 0.0f, 0.0f to 0.0f)),
            "index" to
                mapOf(
                    "b" to LayoutRegion(0.0f to 0.3f, 0.3f to 0.5f),
                    "a" to LayoutRegion(0.0f to 0.5f, 0.3f to 0.7f),
                    "system" to REGION_SYSTEM,
                    "grip(hold)" to REGION_GRIP_HOLD,
                    "grip(toggle)" to REGION_GRIP_TOGGLE,
                    "trigger" to REGION_TRIGGER,
                    "joystick" to LayoutRegion(0.5f to 0.3f, 1.0f to 1.0f),
                    "joystick_btn(toggle)" to
                        LayoutRegion(0.5f to 0.5f, 0.75f to 0.6f, isToggle = true),
                    "joystick_btn(hold)" to LayoutRegion(0.75f to 0.5f, 1.0f to 0.6f),
                    "reset" to REGION_RESET,
                    "touchpad" to LayoutRegion(0.3f to 0.3f, 0.5f to 0.6f),
                    "touchpad_btn" to LayoutRegion(0.3f to 0.6f, 0.5f to 0.7f)),
            "touch" to
                mapOf(
                    "b" to LayoutRegion(0.0f to 0.3f, 0.5f to 0.5f),
                    "a" to LayoutRegion(0.0f to 0.5f, 0.5f to 0.7f),
                    "system" to REGION_SYSTEM,
                    "grip(hold)" to REGION_GRIP_HOLD,
                    "grip(toggle)" to REGION_GRIP_TOGGLE,
                    "trigger" to REGION_TRIGGER,
                    "joystick" to LayoutRegion(0.5f to 0.3f, 1.0f to 1.0f),
                    "joystick_btn(toggle)" to
                        LayoutRegion(0.5f to 0.5f, 0.75f to 0.6f, isToggle = true),
                    "joystick_btn(hold)" to LayoutRegion(0.75f to 0.5f, 1.0f to 0.6f),
                    "reset" to REGION_RESET),
            "touch(skeletal)" to
                mapOf(
                    "a" to LayoutRegion(0.4f to 0.53f, 0.5f to 0.76f),
                    "b" to LayoutRegion(0.4f to 0.3f, 0.5f to 0.53f),
                    "middle" to LayoutRegion(0.0f to 0.3f, 0.4f to 0.53f),
                    "ring" to LayoutRegion(0.0f to 0.53f, 0.4f to 0.76f),
                    "pinky" to LayoutRegion(0.0f to 0.76f, 0.4f to 1.0f),
                    "grip(toggle)" to LayoutRegion(0.4f to 0.76f, 0.8f to 1.0f, isToggle = true),
                    "joystick" to LayoutRegion(0.5f to 0.3f, 1.0f to 1.0f),
                    "joystick_btn(toggle)" to
                        LayoutRegion(0.5f to 0.5f, 0.75f to 0.6f, isToggle = true),
                    "joystick_btn(hold)" to LayoutRegion(0.75f to 0.5f, 1.0f to 0.6f),
                    "trigger" to REGION_TRIGGER,
                    "system" to REGION_SYSTEM,
                    "reset" to REGION_RESET),
            "vive" to
                mapOf(
                    "system" to REGION_SYSTEM,
                    "grip(hold)" to REGION_GRIP_HOLD,
                    "grip(toggle)" to REGION_GRIP_TOGGLE,
                    "trigger" to REGION_TRIGGER,
                    "select" to LayoutRegion(0.3f to 0.3f, 0.7f to 0.4f),
                    "joystick" to LayoutRegion(0.2f to 0.35f, 0.8f to 0.75f, centered = true),
                    "joystick_btn(toggle)" to
                        LayoutRegion(0.0f to 0.3f, 0.2f to 0.5f, isToggle = true),
                    "joystick_btn(hold)" to LayoutRegion(0.0f to 0.5f, 0.2f to 0.7f),
                    "reset" to REGION_RESET),
            "frame" to
                mapOf(
                    "y_up" to LayoutRegion(0.125f to 0.4f, 0.375f to 0.5f),
                    "x_left" to LayoutRegion(0.0f to 0.5f, 0.25f to 0.6f),
                    "b_right" to LayoutRegion(0.25f to 0.5f, 0.5f to 0.6f),
                    "a_down" to LayoutRegion(0.125f to 0.6f, 0.375f to 0.7f),
                    "select" to LayoutRegion(0.8f to 0.7f, 1.0f to 0.8f),
                    "bumper" to LayoutRegion(0.0f to 0.3f, 1.0f to 0.4f),
                    "system" to REGION_SYSTEM,
                    "grip(hold)" to REGION_GRIP_HOLD,
                    "grip(toggle)" to REGION_GRIP_TOGGLE,
                    "trigger" to REGION_TRIGGER,
                    "joystick" to LayoutRegion(0.5f to 0.4f, 1.0f to 1.0f),
                    "joystick_btn(toggle)" to
                        LayoutRegion(0.5f to 0.61f, 0.75f to 0.7f, isToggle = true),
                    "joystick_btn(hold)" to LayoutRegion(0.75f to 0.61f, 1.0f to 0.7f),
                    "reset" to REGION_RESET))

    /** Names for the layout combo box. */
    val names: List<String> = presets.keys.toList()

    /** Writes a layout into the saved control positions (x/y in px, width/height in dp). */
    fun apply(
        prefs: SharedPreferences,
        layout: String,
        screenW: Float,
        screenH: Float,
        density: Float
    ) {
        val regions = presets[layout] ?: return
        val editor = prefs.edit()
        for (spec in specs) {
            val id = spec.id
            val region = regions[id]
            editor.putBoolean("${id}_isDisabled", region == null)
            if (region == null) continue
            val startX = region.startPct.first
            val startY = region.startPct.second
            val width = (region.endPct.first - startX).coerceAtLeast(0f) * screenW
            val height = (region.endPct.second - startY).coerceAtLeast(0f) * screenH
            var x = startX * screenW
            var y = startY * screenH
            if (region.centered) {
                val side = minOf(width, height)
                x += (width - side) / 2f
                y += (height - side) / 2f
            }
            editor.putFloat("${id}_x", x)
            editor.putFloat("${id}_y", y)
            editor.putFloat("${id}_width", width / density)
            editor.putFloat("${id}_height", height / density)
            if (spec is ButtonSpec) editor.putBoolean("${id}_isToggle", region.isToggle)
            if (spec is JoystickSpec) {
                editor.putFloat("${id}_size", minOf(width / density, height / density))
            }
        }
        editor.putString(ControllerPrefs.LAYOUT, layout)
        editor.apply()
    }

    /** Mirrors every saved control position left <-> right. */
    fun flipHorizontal(prefs: SharedPreferences, screenWidthPx: Float, density: Float) {
        val editor = prefs.edit()
        for (spec in specs) {
            val id = spec.id
            if (!prefs.contains("${id}_x")) continue
            val x = prefs.getFloat("${id}_x", 0f)
            val widthPx =
                when (spec) {
                    is JoystickSpec -> prefs.getFloat("${id}_size", 160f) * density
                    is TouchpadSpec -> prefs.getFloat("${id}_width", 120f) * density
                    else -> prefs.getFloat("${id}_width", 80f) * density
                }
            editor.putFloat("${id}_x", screenWidthPx - x - widthPx)
        }
        editor.apply()
    }

    /** null when the control is hidden (and we are not editing). */
    fun createView(
        context: Context,
        spec: ControlSpec,
        prefs: SharedPreferences,
        editMode: Boolean
    ): ControlView? {
        val disabled = prefs.getBoolean("${spec.id}_isDisabled", true)
        if (disabled && !editMode) return null
        return when (spec) {
            is ButtonSpec -> ButtonControlView(context, spec, prefs, editMode)
            is JoystickSpec -> JoystickControlView(context, spec, prefs, editMode)
            is TouchpadSpec -> TouchpadControlView(context, spec, prefs, editMode)
        }
    }
}

// =============================================================================================
// The views. Positions are saved in the "controller" prefs as <id>_x / _y (px) and _width /
// _height (dp), hidden controls as <id>_isDisabled, button mode as <id>_isToggle.
// Edit mode: drag to move, yellow corner to resize, chips to hide / switch toggle and hold.
// =============================================================================================

private const val EDIT_NONE = 0
private const val EDIT_DRAG = 1
private const val EDIT_RESIZE = 2

abstract class ControlView(
    context: Context,
    protected val spec: ControlSpec,
    protected val prefs: SharedPreferences,
    protected val editMode: Boolean,
    defaultWidthDp: Float,
    defaultHeightDp: Float
) : View(context) {
    protected val density = resources.displayMetrics.density
    protected var xPx = prefs.getFloat("${spec.id}_x", spec.defX)
    protected var yPx = prefs.getFloat("${spec.id}_y", spec.defY)
    protected var wDp = prefs.getFloat("${spec.id}_width", defaultWidthDp)
    protected var hDp = prefs.getFloat("${spec.id}_height", defaultHeightDp)
    protected var disabled = prefs.getBoolean("${spec.id}_isDisabled", true)
    protected var showInfo = false

    val widthPx: Int
        get() = (wDp * density).roundToInt()

    val heightPx: Int
        get() = (hDp * density).roundToInt()

    private var editAction = EDIT_NONE
    private var lastRawX = 0f
    private var lastRawY = 0f
    private val chipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88000000.toInt() }
    private val chipText = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFEB3B.toInt() }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val infoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val hideChip = RectF()
    private val toggleChip = RectF()
    private val handle = RectF()
    private val arrow = Path()

    init {
        translationX = xPx
        translationY = yPx
        alpha = if (disabled && editMode) 0.4f else 1f
        isClickable = true
    }

    // ---- what the subclasses provide
    protected abstract fun drawControl(canvas: Canvas)

    protected abstract fun handleTouch(e: MotionEvent): Boolean

    protected open fun toggleChipText(): String? = null

    protected open fun toggleChipColor(): Int = Color.WHITE

    protected open fun onToggleChip() {}

    protected open fun onResize(dxDp: Float, dyDp: Float) {
        wDp = (wDp + dxDp).coerceAtLeast(50f)
        hDp = (hDp + dyDp).coerceAtLeast(50f)
    }

    protected open fun saveGeometry() {
        prefs
            .edit()
            .putFloat("${spec.id}_x", xPx)
            .putFloat("${spec.id}_y", yPx)
            .putFloat("${spec.id}_width", wDp)
            .putFloat("${spec.id}_height", hDp)
            .apply()
    }

    protected fun applySize() {
        val lp = layoutParams ?: return
        lp.width = widthPx
        lp.height = heightPx
        layoutParams = lp
    }

    protected fun drawCenteredLines(canvas: Canvas, text: String, paint: Paint) {
        val lines = text.split("\n")
        val lineHeight = paint.fontSpacing
        var y = height / 2f - lineHeight * lines.size / 2f - paint.ascent()
        for (line in lines) {
            canvas.drawText(line, width / 2f, y, paint)
            y += lineHeight
        }
    }

    override fun onDraw(canvas: Canvas) {
        drawControl(canvas)
        if (editMode) drawEditDecorations(canvas)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean =
        if (editMode) handleEditTouch(event) else handleTouch(event)

    // ---- edit mode
    private fun handleEditTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = e.rawX
                lastRawY = e.rawY
                editAction = EDIT_DRAG
                when {
                    handle.contains(e.x, e.y) -> editAction = EDIT_RESIZE
                    hideChip.contains(e.x, e.y) -> {
                        disabled = !disabled
                        prefs.edit().putBoolean("${spec.id}_isDisabled", disabled).apply()
                        alpha = if (disabled) 0.4f else 1f
                        editAction = EDIT_NONE
                    }
                    toggleChipText() != null && toggleChip.contains(e.x, e.y) -> {
                        onToggleChip()
                        editAction = EDIT_NONE
                    }
                }
                showInfo = editAction != EDIT_NONE
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - lastRawX
                val dy = e.rawY - lastRawY
                lastRawX = e.rawX
                lastRawY = e.rawY
                if (editAction == EDIT_DRAG) {
                    xPx += dx
                    yPx += dy
                    translationX = xPx
                    translationY = yPx
                } else if (editAction == EDIT_RESIZE) {
                    onResize(dx / density, dy / density)
                    applySize()
                }
                if (editAction != EDIT_NONE) invalidate()
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                if (editAction != EDIT_NONE) saveGeometry()
                editAction = EDIT_NONE
                showInfo = false
                invalidate()
            }
        }
        return true
    }

    private fun drawChip(canvas: Canvas, text: String, color: Int, left: Boolean, out: RectF) {
        val pad = 4f * density
        chipText.textSize = 9f * density
        chipText.color = color
        val w = chipText.measureText(text) + 12f * density
        val h = chipText.textSize + 6f * density
        val l = if (left) pad else width - pad - w
        out.set(l, pad, l + w, pad + h)
        canvas.drawRoundRect(out, 4f * density, 4f * density, chipBg)
        val baseline = pad + h / 2f - (chipText.ascent() + chipText.descent()) / 2f
        canvas.drawText(text, l + 6f * density, baseline, chipText)
    }

    private fun drawEditDecorations(canvas: Canvas) {
        drawChip(
            canvas,
            if (disabled) "HIDDEN" else "VISIBLE",
            if (disabled) 0xFFEF5350.toInt() else 0xFF66BB6A.toInt(),
            true,
            hideChip)
        val toggleText = toggleChipText()
        if (toggleText != null) {
            drawChip(canvas, toggleText, toggleChipColor(), false, toggleChip)
        } else {
            toggleChip.setEmpty()
        }

        // resize handle, bottom right
        val hs = 24f * density
        handle.set(width - hs, height - hs, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(handle, 8f * density, 8f * density, handlePaint)
        arrow.reset()
        arrow.moveTo(width - 5f * density, height - 5f * density)
        arrow.lineTo(width - 5f * density, height - 17f * density)
        arrow.lineTo(width - 17f * density, height - 5f * density)
        arrow.close()
        canvas.drawPath(arrow, arrowPaint)

        // numbers while dragging / resizing: pixel position, size and the fractions of the screen
        // (S = start, E = end), the same numbers the layout presets use
        if (showInfo) {
            val parentView = parent as? View
            val sw = (parentView?.width ?: resources.displayMetrics.widthPixels).toFloat()
            val sh = (parentView?.height ?: resources.displayMetrics.heightPixels).toFloat()
            val wPx = wDp * density
            val hPx = hDp * density
            infoPaint.textSize = 10f * density
            val lines =
                listOf(
                    "X:${xPx.roundToInt()} Y:${yPx.roundToInt()}" to Color.GREEN,
                    "W:${wDp.roundToInt()} H:${hDp.roundToInt()}" to Color.CYAN,
                    "S:${"%.2f".format(xPx / sw)},${"%.2f".format(yPx / sh)}" to Color.YELLOW,
                    "E:${"%.2f".format((xPx + wPx) / sw)},${"%.2f".format((yPx + hPx) / sh)}" to
                        Color.YELLOW)
            var y = height / 2f - infoPaint.fontSpacing * lines.size / 2f - infoPaint.ascent()
            for ((text, color) in lines) {
                infoPaint.color = color
                canvas.drawText(text, width / 2f, y, infoPaint)
                y += infoPaint.fontSpacing
            }
        }
    }
}

class ButtonControlView(
    context: Context,
    private val bspec: ButtonSpec,
    prefs: SharedPreferences,
    editMode: Boolean
) : ControlView(context, bspec, prefs, editMode, 80f, 80f) {
    private var toggleMode = prefs.getBoolean("${bspec.id}_isToggle", bspec.defToggle)

    // always the real state, so touch, physical keys, or anything else pressing it all show up
    private val active: Boolean
        get() = bspec.isActive(ControllerSender.state)

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
        }

    /** 0..1: how far the button is pressed (analog buttons), else 0 or 1. */
    private fun level(): Float {
        val analog = bspec.getAnalog?.invoke(ControllerSender.state)
        return (analog?.toFloat() ?: if (active) 1f else 0f).coerceIn(0f, 1f)
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED }
    private val clip = Path()
    private val box = RectF()

    // gray button, filled with red from the bottom by how far it is pressed (0..1). On / off
    // buttons are 0 or 1, so they are all gray or all red. Analog ones show every step between.
    override fun drawControl(canvas: Canvas) {
        val level = level()
        val w = width.toFloat()
        val h = height.toFloat()
        val r = 12f * density
        bg.color = Color.GRAY
        canvas.drawRoundRect(0f, 0f, w, h, r, r, bg)
        if (level > 0f) {
            box.set(0f, 0f, w, h)
            clip.reset()
            clip.addRoundRect(box, r, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)
            canvas.drawRect(0f, h * (1f - level), w, h, fill)
            canvas.restore()
        }
        if (!(editMode && showInfo)) {
            text.textSize = minOf(wDp, hDp) * 0.25f * density
            drawCenteredLines(canvas, bspec.label, text)
        }
    }

    override fun toggleChipText(): String = if (toggleMode) "TOGGLE" else "HOLD"

    override fun toggleChipColor(): Int = if (toggleMode) 0xFF4DB6AC.toInt() else 0xFFFF8A65.toInt()

    override fun onToggleChip() {
        toggleMode = !toggleMode
        prefs.edit().putBoolean("${bspec.id}_isToggle", toggleMode).apply()
        invalidate()
    }

    override fun handleTouch(e: MotionEvent): Boolean {
        val state = ControllerSender.state
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                if (!toggleMode) {
                    bspec.set(state, true)
                    invalidate()
                }
            MotionEvent.ACTION_UP -> {
                if (toggleMode) {
                    // a tap: released on the button
                    if (e.x in 0f..width.toFloat() && e.y in 0f..height.toFloat()) {
                        bspec.set(state, !active) // flips the real state, in sync with key toggles
                    }
                } else {
                    bspec.set(state, false)
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL ->
                if (!toggleMode) {
                    bspec.set(state, false)
                    invalidate()
                }
        }
        return true
    }
}

class JoystickControlView(
    context: Context,
    private val jspec: JoystickSpec,
    prefs: SharedPreferences,
    editMode: Boolean
) : ControlView(context, jspec, prefs, editMode, 160f, 160f) {
    private var knobX = 0f
    private var knobY = 0f
    private var touching = false // a finger is dragging the knob, else it follows the state
    private var lastX = 0f
    private var lastY = 0f
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99444444.toInt() }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF78909C.toInt() }

    init {
        val size = prefs.getFloat("${jspec.id}_size", 160f)
        wDp = size
        hDp = size
    }

    override fun drawControl(canvas: Canvas) {
        val r = width / 2f
        if (!touching) {
            // follows the real state, so physical keys / gamepad sticks move it too
            val state = ControllerSender.state
            knobX = (state.joyX * r).toFloat()
            knobY = (-state.joyY * r).toFloat()
        }
        canvas.drawCircle(r, r, r, bg)
        canvas.drawCircle(r + knobX, r + knobY, r / 2f, knob)
    }

    override fun onResize(dxDp: Float, dyDp: Float) {
        val size = (wDp + (dxDp + dyDp) / 2f).coerceIn(100f, 300f)
        wDp = size
        hDp = size
    }

    override fun saveGeometry() {
        prefs
            .edit()
            .putFloat("${jspec.id}_x", xPx)
            .putFloat("${jspec.id}_y", yPx)
            .putFloat("${jspec.id}_size", wDp)
            .apply()
    }

    override fun handleTouch(e: MotionEvent): Boolean {
        val maxR = width / 2f
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                lastX = e.x
                lastY = e.y
            }
            MotionEvent.ACTION_MOVE -> {
                // relative drag, like the old joystick: the knob follows the finger movement
                var nx = knobX + (e.x - lastX)
                var ny = knobY + (e.y - lastY)
                lastX = e.x
                lastY = e.y
                val dist = hypot(nx, ny)
                if (dist > maxR) {
                    nx = nx / dist * maxR
                    ny = ny / dist * maxR
                }
                knobX = nx
                knobY = ny
                jspec.set(
                    ControllerSender.state, (knobX / maxR).toDouble(), -(knobY / maxR).toDouble())
                invalidate()
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                knobX = 0f
                knobY = 0f
                jspec.set(ControllerSender.state, 0.0, 0.0)
                KeyBindings.refreshAnalog() // a key / stick may still be holding a direction
                invalidate()
            }
        }
        return true
    }
}

class TouchpadControlView(
    context: Context,
    private val tspec: TouchpadSpec,
    prefs: SharedPreferences,
    editMode: Boolean
) : ControlView(context, tspec, prefs, editMode, 120f, 220f) {
    private var touching = false
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF90A4AE.toInt() }
    private val label =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GRAY
            textAlign = Paint.Align.CENTER
        }

    override fun drawControl(canvas: Canvas) {
        // follows the real state, so physical keys / gamepad sticks move the finger dot too
        val state = ControllerSender.state
        val lit = !editMode && (touching || state.touchX != 0.0 || state.touchY != 0.0)
        bg.color = if (lit) 0xFF455A64.toInt() else 0xFF263238.toInt()
        val r = 16f * density
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, bg)
        if (lit) {
            val px = ((state.touchX + 1.0) / 2.0 * width).toFloat()
            val py = ((1.0 - state.touchY) / 2.0 * height).toFloat()
            canvas.drawCircle(px, py, 10f * density, dot)
        }
        if (!editMode) {
            label.textSize = 11f * density
            drawCenteredLines(canvas, tspec.label, label)
        }
    }

    override fun handleTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_MOVE -> {
                touching = true
                val nx = ((e.x / width) * 2f - 1f).toDouble().coerceIn(-1.0, 1.0)
                val ny = (-((e.y / height) * 2f - 1f)).toDouble().coerceIn(-1.0, 1.0)
                tspec.set(ControllerSender.state, nx, ny)
                invalidate()
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                tspec.set(ControllerSender.state, 0.0, 0.0)
                KeyBindings.refreshAnalog() // a key / stick may still be holding a direction
                invalidate()
            }
        }
        return true
    }
}

// =============================================================================================
// The layer InitActivity puts on screen: builds the views from the saved layout.
// =============================================================================================

class ControllerOverlay(context: Context) : FrameLayout(context) {
    private val prefs = ControllerLayouts.prefs(context)

    /** Show hidden controls faded and let them be moved / resized / hidden. */
    var editMode = false
        set(value) {
            field = value
            rebuild()
        }

    init {
        rebuild()
    }

    /** Redraw every control, call when the state was changed from outside (physical inputs). */
    fun refreshControls() {
        for (i in 0 until childCount) getChildAt(i).invalidate()
    }

    /** Call after the layout, the saved positions or the edit mode changed. */
    fun rebuild() {
        removeAllViews()
        for (spec in ControllerLayouts.specs) {
            val view = ControllerLayouts.createView(context, spec, prefs, editMode) ?: continue
            addView(view, FrameLayout.LayoutParams(view.widthPx, view.heightPx))
        }
    }
}
