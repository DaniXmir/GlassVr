package viritualisres.phonevr

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot
import org.json.JSONArray
import org.json.JSONObject

// =============================================================================================
// Physical inputs -> actions. Two kinds of source:
//  - keys: anything Android delivers as a key event (volume buttons, the Bixby / assistant button
//    if the phone passes it to apps, bluetooth keyboards, gamepad buttons)
//  - analog axes: a direction of a gamepad stick, d-pad (hat) or trigger, delivered as motion
//    events. Pushing a stick "left" is the axis X in the - direction, "up" is Y -, and so on.
// Used by InitActivity (dispatchKeyEvent + dispatchGenericMotionEvent), saved as JSON in the
// "controller" prefs.
//
// Actions: a layout button, a function (reset), one of the 4 virtual joystick directions
// joy_x- / joy_x+ / joy_y- / joy_y+ or one of the 4 virtual touchpad directions
// touch_x- / touch_x+ / touch_y- / touch_y+ (y+ = up). A stick direction bound to one of those is
// analog (the knob / finger follows how far the stick is pushed), anything else moving them (a
// key, or a stick direction bound to a button) is full deflection.
// =============================================================================================

/** One binding: a physical key or an axis direction, hold or toggle, and what it does. */
class KeyBinding(
    var keyCode: Int = 0,
    var scanCode: Int = 0,
    var toggle: Boolean = false, // false = hold (default)
    var action: String = "none",
    var axis: Int = -1, // MotionEvent.AXIS_*, -1 = this is not an axis binding
    var axisDir: Int = 0 // +1 / -1: the way the axis has to be pushed
) {
    // runtime only, not saved
    var held = false
    var active = false
    var axisDown = false // axis bound to a button: currently past the press point
    var value = 0f // 0..1, how far this binding pushes its joystick direction
    var axisSeen = false // a trigger key (L2 / R2) whose analog axis was seen, the axis wins

    val isAxis: Boolean
        get() = axis >= 0

    val isBound: Boolean
        get() = keyCode != 0 || scanCode != 0 || isAxis

    fun matches(event: KeyEvent): Boolean =
        if (keyCode != 0) event.keyCode == keyCode else scanCode != 0 && event.scanCode == scanCode

    fun setKey(event: KeyEvent) {
        keyCode = event.keyCode
        scanCode = event.scanCode
        axis = -1
        axisDir = 0
    }

    fun setAxis(newAxis: Int, dir: Int) {
        axis = newAxis
        axisDir = dir
        keyCode = 0
        scanCode = 0
    }

    fun keyLabel(): String =
        when {
            !isBound -> "Bind"
            isAxis -> axisLabel(axis, axisDir)
            keyCode != 0 ->
                KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_").replace('_', ' ')
            else -> "key #$scanCode"
        }
}

/** "X left", "Y up", "HAT X right", "RZ down", "LTRIGGER +" ... */
private fun axisLabel(axis: Int, dir: Int): String {
    val name = MotionEvent.axisToString(axis).removePrefix("AXIS_").replace('_', ' ')
    val horizontal =
        axis == MotionEvent.AXIS_X ||
            axis == MotionEvent.AXIS_Z ||
            axis == MotionEvent.AXIS_RX ||
            axis == MotionEvent.AXIS_HAT_X
    val vertical =
        axis == MotionEvent.AXIS_Y ||
            axis == MotionEvent.AXIS_RZ ||
            axis == MotionEvent.AXIS_RY ||
            axis == MotionEvent.AXIS_HAT_Y
    val word =
        when {
            horizontal -> if (dir < 0) "left" else "right"
            vertical -> if (dir < 0) "up" else "down"
            else -> if (dir < 0) "-" else "+"
        }
    return "$name $word"
}

/** A function that is not a layout button, like reset. Add more here later. */
class ExtraAction(val id: String, val perform: () -> Unit)

object KeyBindings {
    private const val PREF_KEY = "key_bindings"

    /** The 4 directions of the virtual joystick. y+ is up. */
    val JOY_ACTIONS = listOf("joy_x-", "joy_x+", "joy_y-", "joy_y+")

    /** The 4 directions of the virtual touchpad (finger position). y+ is up. */
    val TOUCH_ACTIONS = listOf("touch_x-", "touch_x+", "touch_y-", "touch_y+")

    /** Every action that moves a stick-like control instead of pressing a button. */
    val ANALOG_ACTIONS = JOY_ACTIONS + TOUCH_ACTIONS

    // The layouts have separate virtual buttons grip(hold) / grip(toggle) and joystick_btn(hold) /
    // joystick_btn(toggle) (they write the same state value). In the action combo box they are
    // one entry, "grip" / "joystick_btn"; the Hold / Toggle box of the binding decides the mode.
    // Old saves with the long ids are converted on load (toggle ones also get toggle on).
    private fun baseId(id: String) = id.removeSuffix("(hold)").removeSuffix("(toggle)")

    /** The layout button an action id stands for (any of its hold / toggle variants). */
    private fun findButton(action: String): ButtonSpec? {
        val buttons = ControllerLayouts.specs.filterIsInstance<ButtonSpec>()
        return buttons.firstOrNull { it.id == action }
            ?: buttons.firstOrNull { baseId(it.id) == action }
    }

    /** trigger, grip, pinky, ring, middle: buttons that have an amount 0..1, not just on / off. */
    fun isAnalogButton(action: String) = findButton(action)?.setAnalog != null

    /**
     * Writes the amount of an analog button: the biggest of every binding pushing it (a stick is
     * its value, a held / toggled key is 1).
     */
    private fun updateButtonAnalog(action: String) {
        val setter = findButton(action)?.setAnalog ?: return
        var level = 0f
        for (b in bindings) {
            if (b.action != action) continue
            level =
                maxOf(
                    level,
                    if (b.isAxis || b.axisSeen) b.value else if (b.held || b.active) 1f else 0f)
        }
        setter(ControllerSender.state, level.toDouble())
    }

    private const val DEADZONE = 0.15f // below this a stick counts as centered
    private const val PRESS_AT = 0.5f // axis -> button: pressed above this
    private const val RELEASE_AT = 0.35f // axis -> button: released below this (hysteresis)
    private const val CAPTURE_DELTA = 0.5f // how far a stick axis must move while binding
    // Gamepad triggers (L2 / R2) send an analog axis AND a digital key press at the half point.
    // The axis has to win or the trigger would bind as a plain on / off key, so a trigger axis is
    // caught after a smaller movement, before the key press comes.
    private const val TRIGGER_CAPTURE_DELTA = 0.2f
    private const val CANDIDATE_DELTA = 0.1f

    /** The axes that are looked at while binding a stick / d-pad / trigger. */
    private val AXES =
        intArrayOf(
            MotionEvent.AXIS_X,
            MotionEvent.AXIS_Y,
            MotionEvent.AXIS_Z,
            MotionEvent.AXIS_RZ,
            MotionEvent.AXIS_RX,
            MotionEvent.AXIS_RY,
            MotionEvent.AXIS_HAT_X,
            MotionEvent.AXIS_HAT_Y,
            MotionEvent.AXIS_LTRIGGER,
            MotionEvent.AXIS_RTRIGGER,
            MotionEvent.AXIS_BRAKE,
            MotionEvent.AXIS_GAS)

    val bindings = ArrayList<KeyBinding>()

    val extraActions =
        listOf(
            ExtraAction("reset") {
                ControllerSender.reset()
                ControllerLayouts.flashReset()
            })

    /**
     * What the action combo box offers: none, the extra functions, the joystick and touchpad
     * directions, every button of the layouts (hold / toggle variants of a button are one entry).
     */
    val actionIds: List<String>
        get() =
            listOf("none") +
                extraActions.map { it.id } +
                JOY_ACTIONS +
                TOUCH_ACTIONS +
                ControllerLayouts.specs
                    .filterIsInstance<ButtonSpec>()
                    .map { baseId(it.id) }
                    .distinct()
                    .filter { id -> extraActions.none { it.id == id } }

    /** Called after an input changed the controller state, so the on screen controls redraw. */
    @Volatile var onStateChanged: (() -> Unit)? = null

    // ---- capturing: while active the next key press / stick push is not an action, it is the
    // source for a new binding

    @Volatile private var captureKey: ((KeyEvent) -> Unit)? = null
    @Volatile private var captureAxis: ((Int, Int) -> Unit)? = null
    private val baseline = HashMap<Int, Float>() // resting value of each axis when capture began
    private var candidate: Pair<Int, Int>? = null // (axis, dir) that moved most so far
    private var candidateDelta = 0f

    /** The analog axes a gamepad trigger key (L2 / R2) also sends. */
    private fun triggerAxes(keyCode: Int): IntArray? =
        when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_L2 ->
                intArrayOf(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE)
            KeyEvent.KEYCODE_BUTTON_R2 ->
                intArrayOf(MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS)
            else -> null
        }

    private val handler = Handler(Looper.getMainLooper())

    /** Live readout for the Actions tab: the last key and the axes that are moving. */
    @Volatile var onInputDebug: ((String) -> Unit)? = null
    private var lastKeyText = "-"
    private var lastAxisText = "-"

    private fun pushDebug() {
        onInputDebug?.invoke("Last key: $lastKeyText\nAxes moving: $lastAxisText")
    }

    private fun isTriggerAxis(axis: Int) =
        axis == MotionEvent.AXIS_LTRIGGER ||
            axis == MotionEvent.AXIS_RTRIGGER ||
            axis == MotionEvent.AXIS_BRAKE ||
            axis == MotionEvent.AXIS_GAS

    fun startCapture(onKey: (KeyEvent) -> Unit, onAxis: (axis: Int, dir: Int) -> Unit) {
        baseline.clear()
        candidate = null
        candidateDelta = 0f
        captureKey = onKey
        captureAxis = onAxis
    }

    fun stopCapture() {
        captureKey = null
        captureAxis = null
    }

    fun load(prefs: SharedPreferences) {
        bindings.clear()
        val text = prefs.getString(PREF_KEY, null) ?: return
        try {
            val array = JSONArray(text)
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val saved = o.optString("action", "none")
                val legacyToggle = saved.endsWith("(toggle)")
                bindings.add(
                    KeyBinding(
                        o.optInt("key", 0),
                        o.optInt("scan", 0),
                        legacyToggle || o.optBoolean("toggle", false),
                        baseId(saved),
                        o.optInt("axis", -1),
                        o.optInt("axisDir", 0)))
            }
        } catch (e: Exception) {
            bindings.clear()
        }
    }

    fun save(prefs: SharedPreferences) {
        val array = JSONArray()
        for (b in bindings) {
            array.put(
                JSONObject()
                    .put("key", b.keyCode)
                    .put("scan", b.scanCode)
                    .put("toggle", b.toggle)
                    .put("action", b.action)
                    .put("axis", b.axis)
                    .put("axisDir", b.axisDir))
        }
        prefs.edit().putString(PREF_KEY, array.toString()).apply()
    }

    /**
     * Call for every key event. Returns true when the event was used (a bound key, or the key that
     * is being captured), then it must not reach anything else (no volume change). [typing] = a
     * text field has focus, bound keys are left alone then so it can be typed into.
     */
    fun handle(event: KeyEvent, typing: Boolean): Boolean {
        if (onInputDebug != null && event.repeatCount == 0) {
            val name = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
            lastKeyText =
                "$name (${event.keyCode}) ${if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"}"
            pushDebug()
        }
        val capture = captureKey
        if (capture != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val axisCapture = captureAxis
                val moved = candidate
                val isTriggerKey =
                    event.keyCode == KeyEvent.KEYCODE_BUTTON_L2 ||
                        event.keyCode == KeyEvent.KEYCODE_BUTTON_R2
                // a trigger's key press: bind its analog axis instead, if it was seen moving
                if (isTriggerKey && moved != null && axisCapture != null) {
                    axisCapture(moved.first, moved.second)
                } else if (isTriggerKey) {
                    // the axis event may come just after the key, wait a moment for it
                    handler.postDelayed(
                        {
                            val keyCap = captureKey
                            if (keyCap != null) { // still capturing: nothing else bound it
                                val late = candidate
                                val axisCap = captureAxis
                                if (late != null && axisCap != null)
                                    axisCap(late.first, late.second)
                                else keyCap(event)
                            }
                        },
                        150)
                } else capture(event)
            }
            return true // the release of the key is swallowed too
        }
        if (typing) return false
        var used = false
        for (b in bindings) {
            if (b.isAxis || !b.isBound || b.action == "none" || !b.matches(event)) continue
            used = true
            execute(b, event)
        }
        if (used) onStateChanged?.invoke()
        return used
    }

    /**
     * Call for every generic motion event (InitActivity.dispatchGenericMotionEvent): gamepad
     * sticks, d-pad hats and triggers. Same return value / [typing] meaning as [handle].
     */
    fun handleMotion(event: MotionEvent, typing: Boolean): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
            event.actionMasked != MotionEvent.ACTION_MOVE)
            return false

        if (onInputDebug != null) {
            val text =
                AXES.filter { abs(event.getAxisValue(it)) > 0.05f }
                    .joinToString(" ") {
                        MotionEvent.axisToString(it).removePrefix("AXIS_") +
                            " " +
                            "%.2f".format(event.getAxisValue(it))
                    }
                    .ifEmpty { "-" }
            if (text != lastAxisText) {
                lastAxisText = text
                pushDebug()
            }
        }

        val capture = captureAxis
        if (capture != null) {
            for (axis in AXES) {
                val v = event.getAxisValue(axis)
                val base = baseline.getOrPut(axis) { v }
                val delta = abs(v - base)
                val needed = if (isTriggerAxis(axis)) TRIGGER_CAPTURE_DELTA else CAPTURE_DELTA
                if (delta > needed) {
                    capture(axis, if (v > base) 1 else -1)
                    break
                }
                if (delta > CANDIDATE_DELTA && delta > candidateDelta) {
                    candidate = axis to (if (v > base) 1 else -1)
                    candidateDelta = delta
                }
            }
            return true
        }
        if (typing) return false

        var used = false
        var joyChanged = false
        var touchChanged = false
        val buttonsChanged = HashSet<String>()
        for (b in bindings) {
            // a trigger key (L2 / R2) on an analog button reads the trigger's axis once it is seen
            val tAxes =
                if (!b.isAxis && b.action != "none" && isAnalogButton(b.action))
                    triggerAxes(b.keyCode)
                else null
            if (tAxes != null) {
                val raw = tAxes.maxOf { event.getAxisValue(it) }
                if (raw > 0f) b.axisSeen = true
                if (b.axisSeen) {
                    used = true
                    val v = ((raw - DEADZONE) / (1f - DEADZONE)).coerceIn(0f, 1f)
                    if (v != b.value) {
                        b.value = v
                        buttonsChanged.add(b.action)
                    }
                }
                continue
            }
            if (!b.isAxis || b.action == "none") continue
            used = true
            // positive = pushed the way this binding is bound to
            val raw = event.getAxisValue(b.axis) * b.axisDir
            if (b.action in ANALOG_ACTIONS) {
                // analog: dead zone, then rescaled so the knob starts moving from the center
                val v = ((raw - DEADZONE) / (1f - DEADZONE)).coerceIn(0f, 1f)
                if (v != b.value) {
                    b.value = v
                    if (b.action in JOY_ACTIONS) joyChanged = true else touchChanged = true
                }
            } else if (isAnalogButton(b.action)) {
                // trigger / grip / fingers: the button is pressed by the amount the stick is pushed
                val v = ((raw - DEADZONE) / (1f - DEADZONE)).coerceIn(0f, 1f)
                if (v != b.value) {
                    b.value = v
                    buttonsChanged.add(b.action)
                }
            } else {
                val pressed = if (b.axisDown) raw > RELEASE_AT else raw > PRESS_AT
                if (pressed != b.axisDown) {
                    b.axisDown = pressed
                    press(b, pressed)
                }
            }
        }
        if (joyChanged) updateAnalog("joy_x+")
        if (touchChanged) updateAnalog("touch_x+")
        for (action in buttonsChanged) updateButtonAnalog(action)
        if (used) onStateChanged?.invoke()
        return used
    }

    private fun execute(b: KeyBinding, event: KeyEvent) {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (!down && event.action != KeyEvent.ACTION_UP) return
        if (down && event.repeatCount > 0) return // key repeat while held
        press(b, down)
    }

    /** A binding went down / up (a key, or an axis crossing its press point). */
    private fun press(b: KeyBinding, down: Boolean) {
        val extra = extraActions.firstOrNull { it.id == b.action }
        if (extra != null) {
            if (b.action == "reset") ControllerLayouts.resetHeld = down // glow while held
            if (down) extra.perform() // a function runs once per press, hold / toggle do not matter
            return
        }
        if (b.action in ANALOG_ACTIONS) {
            // not analog (a key, ...): full deflection while held, or on / off for toggle
            if (b.toggle) {
                if (!down) return
                b.active = !b.active
                b.value = if (b.active) 1f else 0f
            } else {
                b.held = down
                b.value = if (down) 1f else 0f
            }
            updateAnalog(b.action)
            return
        }
        if (b.axisSeen && isAnalogButton(b.action)) return // its axis gives the amount, not the key
        val spec = findButton(b.action) ?: return
        if (b.toggle) {
            if (!down) return
            b.active = !b.active
        } else {
            b.held = down
        }
        if (spec.setAnalog != null) updateButtonAnalog(b.action) // full press, combined with sticks
        else spec.set(ControllerSender.state, b.held || b.active)
    }

    /** Recomputes the control (joystick or touchpad) that [action] moves. */
    private fun updateAnalog(action: String) {
        if (action in JOY_ACTIONS) updateStick("joystick", JOY_ACTIONS, circle = true)
        else if (action in TOUCH_ACTIONS) updateStick("touchpad", TOUCH_ACTIONS, circle = false)
    }

    /**
     * Adds up every binding pushing one of [dirs] (x-, x+, y-, y+) and writes the result to the
     * control. The joystick is a circle, the touchpad a square.
     */
    private fun updateStick(controlId: String, dirs: List<String>, circle: Boolean) {
        var x = 0f
        var y = 0f
        for (b in bindings) {
            when (b.action) {
                dirs[0] -> x -= b.value
                dirs[1] -> x += b.value
                dirs[2] -> y -= b.value
                dirs[3] -> y += b.value
            }
        }
        if (circle) {
            val len = hypot(x, y)
            if (len > 1f) {
                x /= len
                y /= len
            }
        } else {
            x = x.coerceIn(-1f, 1f)
            y = y.coerceIn(-1f, 1f)
        }
        val state = ControllerSender.state
        when (val spec = ControllerLayouts.specs.firstOrNull { it.id == controlId }) {
            is JoystickSpec -> spec.set(state, x.toDouble(), y.toDouble())
            is TouchpadSpec -> spec.set(state, x.toDouble(), y.toDouble())
            else -> {}
        }
    }

    /**
     * Touching the virtual joystick / touchpad overwrites the state, call this when the touch ends
     * so a direction that is still held by a key / stick comes back.
     */
    fun refreshAnalog() {
        if (bindings.any { it.action in JOY_ACTIONS && it.value != 0f }) updateAnalog("joy_x+")
        if (bindings.any { it.action in TOUCH_ACTIONS && it.value != 0f }) updateAnalog("touch_x+")
    }

    /**
     * Lets go of a binding that is currently pressing its button / pushing the joystick (before it
     * changes / is deleted).
     */
    fun release(b: KeyBinding) {
        val wasOn = b.held || b.active || b.axisDown || b.value != 0f
        val wasButtonOn = b.held || b.active || b.axisDown || b.value != 0f
        b.held = false
        b.active = false
        b.axisDown = false
        b.value = 0f
        if (wasButtonOn) {
            val spec = findButton(b.action)
            if (spec?.setAnalog != null) updateButtonAnalog(b.action) // other bindings may hold it
            else spec?.set?.invoke(ControllerSender.state, false)
        }
        if (wasOn && b.action in ANALOG_ACTIONS) updateAnalog(b.action)
        if (wasOn) onStateChanged?.invoke()
    }

    fun releaseAll() {
        for (b in bindings) release(b)
    }
}

// =============================================================================================
// The settings UI: one row per binding + "Add another binding" under the last one.
// =============================================================================================

private fun darkAdapter(context: Context, items: List<String>): ArrayAdapter<String> {
    val adapter =
        object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.WHITE)
                    textSize = 12f
                }

            override fun getDropDownView(
                position: Int,
                convertView: View?,
                parent: ViewGroup
            ): View =
                (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.WHITE)
                    setBackgroundColor(0xFF202020.toInt())
                }
        }
    adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    return adapter
}

/** [bind button] [hold / toggle checkbox] [actions combo box] [delete button] */
class BindingRowView(context: Context, val binding: KeyBinding, private val owner: BindingsPanel) :
    LinearLayout(context) {
    private val bindButton = Button(context)
    private val modeBox = CheckBox(context)
    private val actionSpinner = Spinner(context)
    private val deleteButton = Button(context)

    /** Functions ignore hold / toggle, and so does a stick that is read analog. */
    private fun modeApplies() =
        binding.action != "reset" &&
            !(binding.isAxis &&
                (binding.action in KeyBindings.ANALOG_ACTIONS ||
                    KeyBindings.isAnalogButton(binding.action)))

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL

        bindButton.textSize = 12f
        bindButton.isAllCaps = false
        bindButton.setOnClickListener { owner.startCapture(this) }

        // hold is the default (unchecked), checked = one press on, the next one off
        modeBox.textSize = 12f
        modeBox.setTextColor(Color.WHITE)
        modeBox.isChecked = binding.toggle
        modeBox.text = if (binding.toggle) "Toggle" else "Hold"
        modeBox.setOnCheckedChangeListener { _, on ->
            KeyBindings.release(binding)
            binding.toggle = on
            modeBox.text = if (on) "Toggle" else "Hold"
            owner.changed()
        }

        val ids = KeyBindings.actionIds
        actionSpinner.adapter = darkAdapter(context, ids)
        actionSpinner.setSelection(ids.indexOf(binding.action).coerceAtLeast(0), false)
        actionSpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    KeyBindings.release(binding)
                    binding.action = ids[position]
                    modeBox.isEnabled = modeApplies()
                    owner.changed()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        deleteButton.text = "X"
        deleteButton.textSize = 12f
        deleteButton.setOnClickListener { owner.delete(this) }

        addView(bindButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            modeBox,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(
            actionSpinner, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        addView(
            deleteButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        refresh()
    }

    fun refresh() {
        bindButton.text = if (owner.isCapturing(this)) "Press a key..." else binding.keyLabel()
        modeBox.isEnabled = modeApplies()
    }
}

/** All bindings, built from KeyBindings.bindings (call KeyBindings.load first). */
class BindingsPanel(context: Context, private val prefs: SharedPreferences) :
    LinearLayout(context) {
    private val rows = LinearLayout(context).apply { orientation = VERTICAL }
    private var capturing: BindingRowView? = null

    // what the phone receives right now, to check what a controller really sends
    private val monitor =
        TextView(context).apply {
            text = "Last key: -\nAxes moving: -"
            setTextColor(0xFF80CBC4.toInt())
            textSize = 11f
        }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        KeyBindings.onInputDebug = { text -> monitor.text = text }
    }

    override fun onDetachedFromWindow() {
        KeyBindings.onInputDebug = null
        super.onDetachedFromWindow()
    }

    init {
        orientation = VERTICAL
        addView(monitor)
        addView(rows)
        for (b in KeyBindings.bindings) rows.addView(BindingRowView(context, b, this), rowParams())
        addView(
            Button(context).apply {
                text = "Add another binding"
                setOnClickListener { add() }
            },
            rowParams())
    }

    private fun rowParams() =
        LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = (6 * resources.displayMetrics.density).toInt() }

    fun isCapturing(row: BindingRowView) = capturing === row

    fun startCapture(row: BindingRowView) {
        val previous = capturing
        cancelCapture()
        if (previous === row) return // second tap on the same Bind button = cancel
        capturing = row
        KeyBindings.startCapture(
            onKey = { event -> finishCapture { it.setKey(event) } },
            onAxis = { axis, dir -> finishCapture { it.setAxis(axis, dir) } })
        row.refresh()
    }

    fun cancelCapture() {
        val row = capturing
        capturing = null
        KeyBindings.stopCapture()
        row?.refresh()
    }

    private fun finishCapture(assign: (KeyBinding) -> Unit) {
        val row = capturing ?: return
        KeyBindings.release(row.binding)
        assign(row.binding)
        cancelCapture()
        changed()
    }

    private fun add() {
        val binding = KeyBinding()
        KeyBindings.bindings.add(binding)
        rows.addView(BindingRowView(context, binding, this), rowParams())
        changed()
    }

    fun delete(row: BindingRowView) {
        if (capturing === row) cancelCapture()
        KeyBindings.release(row.binding)
        KeyBindings.bindings.remove(row.binding)
        rows.removeView(row)
        changed()
    }

    fun changed() {
        KeyBindings.save(prefs)
    }
}
