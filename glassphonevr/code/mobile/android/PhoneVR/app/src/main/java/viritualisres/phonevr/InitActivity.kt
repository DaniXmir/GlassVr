package viritualisres.phonevr

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.decode.GifDecoder
import coil.load
import java.util.Locale

class InitActivity : AppCompatActivity() {

    private val noGvrFlavour = BuildConfig.FLAVOR.equals("noGvr")

    // pages of the settings tabs: 0 tracking, 1 headset, 2 controller, 3 actions, 4 extra, 5
    // credits
    private var tabPages: List<LinearLayout> = emptyList()
    private var bindingsPanel: BindingsPanel? = null

    // which phone orientation the Settings button is shown in (see RotationLock.kt)
    private lateinit var rotationLock: RotationLock

    // controller / tracker buttons drawn on this screen (glassvr driver, not ALVR)
    private lateinit var ctlPrefs: SharedPreferences
    private var controllerOverlay: ControllerOverlay? = null
    private var packetSpinner: Spinner? = null
    private var ctlHint: TextView? = null

    // tracking controls (built in code, see addTrackingControls)
    private var cloudBox: LinearLayout? = null
    private var cloudIdEdit: EditText? = null
    private var statusText: TextView? = null

    // full screen camera preview with the scanned green dots (only while scanning / re-syncing)
    private var previewOverlay: FrameLayout? = null
    private var previewStatus: TextView? = null
    private var previewUpload: Button? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ctlPrefs = ControllerLayouts.prefs(this)
        rotationLock = RotationLock(this, ctlPrefs)

        // switch the layout based on flavour
        if (noGvrFlavour) {
            setContentView(R.layout.activity_init_nogvr)
        } else {
            setContentView(R.layout.activity_init)
        }

        // black screen: the controller buttons are drawn on it, plus one "Settings" dropdown that
        // holds everything else (ALVR button, remember choice, tracking + controller settings)
        buildSettingsDropdown()

        Tracking.start(this)
        addTrackingControls()
        addControllerControls()

        // actions tab: physical keys bound to layout buttons / functions
        KeyBindings.load(ctlPrefs)
        val bindings = BindingsPanel(this, ctlPrefs)
        bindingsPanel = bindings
        tabPages[3].addView(bindings)

        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val swVRemember = findViewById<SwitchCompat>(R.id.remeber_server)
        swVRemember.isChecked = prefs.getBoolean("remember", false)

        // check if alvr_server setting exists == first run
        // if user has chosen to show server selection menu from respective main activities,
        // ALVRActivity or MainActivity
        // Not kept in Resume() to prevent looping when coming back from AlvrActivity, or others
        if (prefs.contains("alvr_server") && prefs.getBoolean("remember", false)) {
            val intentClass =
                if (!prefs.getBoolean("alvr_server", false) && !noGvrFlavour)
                    MainActivity::class.java
                else ALVRActivity::class.java

            startActivity(Intent(this, intentClass))
        }

        swVRemember.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("remember", isChecked).apply()
            if (!isChecked) {
                prefs.edit().remove("alvr_server").apply()
            }
        }
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        Tracking.start(this)
        Tracking.onChanged = { refreshTrackingUi() }
        loadControllerSettings()
        if (ctlPrefs.getBoolean(ControllerPrefs.STREAMING, false)) startControllerStreaming()
        controllerOverlay?.rebuild()
        KeyBindings.onStateChanged = { controllerOverlay?.refreshControls() }
        refreshTrackingUi()
    }

    override fun onPause() {
        Tracking.onChanged = null
        setPreview(false)
        stopControllerStreaming() // no camera pose while paused, do not send stale packets
        bindingsPanel?.cancelCapture()
        KeyBindings
            .releaseAll() // a key that is held while the screen goes away must not stay pressed
        KeyBindings.onStateChanged = null
        Tracking.stop()
        super.onPause()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)

        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())

            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rotationLock.onRotated()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)

        if (hasFocus) {
            hideSystemBars()
        }
    }

    // physical keys bound in the Actions tab (volume, assistant button, keyboard, gamepad, ...)
    //    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    //        if (KeyBindings.handle(event, currentFocus is EditText)) return true
    //        return super.dispatchKeyEvent(event)
    //    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val typing = currentFocus is EditText

        // Custom bindings get priority.
        if (KeyBindings.handle(event, typing)) return true

        // Never let these buttons activate Android UI elements.
        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A,
            KeyEvent.KEYCODE_BUTTON_START,
            KeyEvent.KEYCODE_BUTTON_SELECT -> return true
        }

        // Block D-pad navigation outside text fields.
        if (!typing) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER -> return true
            }
        }

        // Consume other unbound gamepad events so they cannot activate focused views.
        val controllerInput =
            event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
                event.isFromSource(InputDevice.SOURCE_DPAD) ||
                event.isFromSource(InputDevice.SOURCE_JOYSTICK)

        if (controllerInput) {
            val isDpad =
                event.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT

            if (!typing || !isDpad) return true
        }

        return super.dispatchKeyEvent(event)
    }

    // gamepad sticks / d-pad / triggers bound in the Actions tab arrive as motion events
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (KeyBindings.handleMotion(event, currentFocus is EditText)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    // back closes the scan preview (cancels the scan) instead of leaving the app
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (previewOverlay != null) {
            Tracking.cancelCloud()
            refreshTrackingUi()
        } else {
            super.onBackPressed()
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String) =
        TextView(this).apply {
            text = t
            setTextColor(Color.WHITE)
            setPadding(0, dp(8), 0, 0)
        }

    // spinner with white text on the dark panel
    private fun whiteAdapter(items: Array<String>): ArrayAdapter<String> {
        val adapter =
            object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    (super.getView(position, convertView, parent) as TextView).apply {
                        setTextColor(Color.WHITE)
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

    // combo box, onPick is only called when the user picks something (not for the start value)
    private fun combo(items: List<String>, selected: Int, onPick: (Int) -> Unit): Spinner =
        Spinner(this).apply {
            adapter = whiteAdapter(items.toTypedArray())
            setSelection(selected.coerceIn(0, items.size - 1), false)
            onItemSelectedListener =
                object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(
                        parent: AdapterView<*>?,
                        view: View?,
                        position: Int,
                        id: Long
                    ) {
                        onPick(position)
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
        }

    private fun check(text: String, checked: Boolean, onChange: (Boolean) -> Unit) =
        CheckBox(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            isChecked = checked
            setOnCheckedChangeListener { _, isOn -> onChange(isOn) }
        }

    private fun field(value: String, inputType: Int, onChange: (String) -> Unit): EditText =
        EditText(this).apply {
            this.inputType = inputType
            setSingleLine()
            setTextColor(Color.WHITE)
            setText(value)
            addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}

                    override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}

                    override fun afterTextChanged(s: Editable?) {
                        onChange(s?.toString() ?: "")
                    }
                })
        }

    // small clickable image that opens a link in the browser
    private fun linkImage(imageRes: Int, url: String): ImageView =
        ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = url
            setImageResource(imageRes)
            setOnClickListener { openLink(url) }
        }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No browser found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestCameraIfNeeded() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    // Black screen. The controller buttons are drawn on it (bottom layer). On top is a "Settings"
    // header button; tapping it opens / closes a panel below it (inside a ScrollView that is only
    // as tall as its content, so touches below it reach the buttons). Every button / switch from
    // the xml layout (ALVR button, remember choice, ...) is moved into that panel. Logo, labels
    // and all other texts are dropped.
    @Suppress("DEPRECATION")
    private fun buildSettingsDropdown() {
        val root = findViewById<ViewGroup>(android.R.id.content).getChildAt(0) ?: return

        val buttons = ArrayList<View>()

        fun collect(v: View) {
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) collect(v.getChildAt(i))
            } else if (v is Button && v.visibility != View.GONE) {
                buttons.add(v) // Button also covers the SwitchCompat
            }
        }
        collect(root)

        fun params() =
            LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) }

        val panel =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFF161616.toInt())
                setPadding(dp(12), dp(8), dp(12), dp(12))
                visibility = View.GONE // closed until the header is tapped
            }
        // ---- tabs: Tracking / Headset / Controller / Extra / Credits
        val tabNames = listOf("Tracking", "Headset", "Controller", "Actions", "Extra", "Credits")
        val pages =
            tabNames.map {
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                }
            }
        tabPages = pages
        val tabButtons = ArrayList<TextView>()
        val tabPrefs = getSharedPreferences("prefs", MODE_PRIVATE)

        fun selectTab(index: Int) {
            for (i in pages.indices) {
                pages[i].visibility = if (i == index) View.VISIBLE else View.GONE
                tabButtons[i].setBackgroundColor(
                    if (i == index) 0xFF3F51B5.toInt() else 0xFF2A2A2A.toInt())
            }
            tabPrefs.edit().putInt("settings_tab", index).apply()
        }

        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabNames.forEachIndexed { index, name ->
            val tab =
                TextView(this).apply {
                    text = name
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    setOnClickListener { selectTab(index) }
                }
            tabButtons.add(tab)
            tabBar.addView(
                tab,
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { rightMargin = dp(4) })
        }
        panel.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(tabBar)
            })
        for (page in pages) panel.addView(page)

        // headset page: the ALVR button and the remember switch (renamed) from the xml layout
        for (b in buttons) {
            (b.parent as? ViewGroup)?.removeView(b)
            // the switch text would be dark on the dark background
            if (b is CompoundButton) b.setTextColor(Color.WHITE)
            if (b.id == R.id.remeber_server && b is TextView) b.text = "Auto start ALVR"
            pages[1].addView(b, params())
        }

        // Extra page
        pages[4].addView(label("Show settings"))
        pages[4].addView(
            combo(RotationLock.MODES, rotationLock.modeIndex) { rotationLock.setMode(it) })
        pages[4].addView(
            check("disable orientation warning toast", rotationLock.toastDisabled) {
                rotationLock.setToastDisabled(it)
            })

        // Credits page
        pages[5].addView(label("made by DaniXmir!"), params())

        val gifView =
            ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "Alert Button"

                load(R.drawable.fix_anim) { decoderFactory(GifDecoder.Factory()) }

                setOnClickListener {
                    val alertContext =
                        ContextThemeWrapper(this@InitActivity, android.R.style.Theme_Dialog)

                    AlertDialog.Builder(alertContext)
                        .setTitle(";P")
                        .setMessage("OUCH!")
                        .setPositiveButton("sorry!", null)
                        .show()
                }
            }
        pages[5].addView(
            gifView,
            LinearLayout.LayoutParams(dp(300), dp(300)).apply {
                gravity = Gravity.CENTER
                topMargin = dp(8)
            })
        // three small link images in a row
        pages[5].addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                for ((image, url) in
                    listOf(
                        R.drawable.github to "https://github.com/DaniXmir/GlassVr",
                        R.drawable.youtube to "https://www.youtube.com/@danixmir106",
                        R.drawable.discord to "https://discord.gg/jyvWdKBpPj")) {
                    addView(
                        linkImage(image, url),
                        LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                            marginStart = dp(8)
                            marginEnd = dp(8)
                        })
                }
            },
            params())

        pages[5].addView(label("ALVR integration forked from PhoneVR"), params())

        val gifView2 =
            ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "Alert Button"

                load(R.drawable.logopvr) { decoderFactory(GifDecoder.Factory()) }

                //                setOnClickListener {
                //                    val alertContext =
                //                        ContextThemeWrapper(this@InitActivity,
                // android.R.style.Theme_Dialog)
                //
                //                    AlertDialog.Builder(alertContext)
                //                        .setTitle(";P")
                //                        .setMessage("OUCH!")
                //                        .setPositiveButton("ok", null)
                //                        .show()
                //                }
            }
        pages[5].addView(
            gifView2,
            LinearLayout.LayoutParams(dp(300), dp(300)).apply {
                gravity = Gravity.CENTER
                topMargin = dp(8)
            })

        // one small link image under the logo
        pages[5].addView(
            linkImage(R.drawable.github, "https://github.com/PhoneVR-Developers/PhoneVR"),
            LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                gravity = Gravity.CENTER
                topMargin = dp(8)
            })

        val header =
            Button(this).apply {
                text = "Settings \u25BC"

                // same look as ButtonControlView: gray rounded rect, red while pressed, white text
                fun shape(color: Int) =
                    GradientDrawable().apply {
                        setColor(color)
                        cornerRadius = dp(12).toFloat()
                    }
                background =
                    StateListDrawable().apply {
                        addState(intArrayOf(android.R.attr.state_pressed), shape(Color.RED))
                        addState(intArrayOf(), shape(Color.GRAY))
                    }
                stateListAnimator = null // no Material elevation / shadow
                isAllCaps = false
                setTextColor(Color.WHITE)
                minHeight = dp(48)

                setOnClickListener {
                    val open = panel.visibility != View.VISIBLE
                    panel.visibility = if (open) View.VISIBLE else View.GONE
                    text = if (open) "Settings \u25B2" else "Settings \u25BC"
                }
            }

        val col =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
                addView(header, params())
                addView(panel, params())
            }

        val overlay = ControllerOverlay(this)
        controllerOverlay = overlay

        // black everywhere, including behind the system bars
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        val settingsScroll = ScrollView(this@InitActivity).apply { addView(col) }
        setContentView(
            FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                addView(
                    overlay,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(
                    settingsScroll,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP))
            })

        // hide the whole settings column (so it does not block touches) in the orientation the
        // user picked in Extra -> Show settings, and close the panel when it gets hidden
        rotationLock.attach(settingsScroll) {
            panel.visibility = View.GONE
            header.text = "Settings \u25BC"
        }
    }

    // ------------------------------------------------------------------ tracking controls
    // Built in code so no extra xml files are needed. Everything is saved by Tracking.kt in the
    // "prefs" SharedPreferences and read by alvr_main.cpp through Tracking's native bridge.
    private fun addTrackingControls() {
        // ---- mode combo box
        val modes = listOf("imu", "origin", "cloud anchor")
        val modeSpinner =
            combo(modes, Tracking.mode) { position ->
                Tracking.setMode(position)
                cloudBox?.visibility =
                    if (position == Tracking.MODE_CLOUD_ANCHOR) View.VISIBLE else View.GONE
                if (position != Tracking.MODE_IMU) requestCameraIfNeeded()
                refreshTrackingUi()
            }

        // ---- position offset "spin boxes": - / value / +
        fun offsetRow(axis: Int, name: String): LinearLayout {
            val edit =
                field(
                    String.format(Locale.US, "%.3f", Tracking.getOffset(axis)),
                    InputType.TYPE_CLASS_NUMBER or
                        InputType.TYPE_NUMBER_FLAG_SIGNED or
                        InputType.TYPE_NUMBER_FLAG_DECIMAL) { text ->
                        text.toDoubleOrNull()?.let { Tracking.setOffset(axis, it) }
                    }

            fun step(delta: Double) {
                val v = Tracking.getOffset(axis) + delta
                edit.setText(String.format(Locale.US, "%.3f", v))
            }

            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    TextView(this@InitActivity).apply {
                        text = "$name  "
                        setTextColor(Color.WHITE)
                    })
                addView(
                    Button(this@InitActivity).apply {
                        text = "-"
                        setOnClickListener { step(-0.05) }
                    })
                addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(
                    Button(this@InitActivity).apply {
                        text = "+"
                        setOnClickListener { step(0.05) }
                    })
            }
        }

        // ---- cloud anchor section (only shown in cloud anchor mode)
        val cloud =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility =
                    if (Tracking.mode == Tracking.MODE_CLOUD_ANCHOR) View.VISIBLE else View.GONE
            }
        cloud.addView(label("Cloud anchor id (use the same id on every phone)"))
        val idEdit = field(Tracking.cloudId, InputType.TYPE_CLASS_TEXT) { Tracking.setCloudId(it) }
        cloud.addView(idEdit)

        // only New scan here, Upload and Cancel are in the scan overlay while scanning
        cloud.addView(
            Button(this).apply {
                text = "New scan"
                setOnClickListener {
                    if (Tracking.mode == Tracking.MODE_CLOUD_ANCHOR) requestCameraIfNeeded()
                    Tracking.hostCloudAnchor()
                    refreshTrackingUi()
                }
            })

        // ---- status line (every mode), shows errors like "camera permission needed"
        val status =
            TextView(this).apply {
                setTextColor(Color.WHITE)
                setPadding(0, dp(8), 0, 0)
            }

        // ---- vertical pitch offset and phone vertical / horizontal (used by the controller
        // packets)
        val pitchEdit =
            field(
                ctlPrefs.getFloat(ControllerPrefs.PITCH, -90f).toString(),
                InputType.TYPE_CLASS_NUMBER or
                    InputType.TYPE_NUMBER_FLAG_SIGNED or
                    InputType.TYPE_NUMBER_FLAG_DECIMAL) { text ->
                    text.toDoubleOrNull()?.let {
                        ControllerSender.pitchOffset = it
                        ctlPrefs.edit().putFloat(ControllerPrefs.PITCH, it.toFloat()).apply()
                    }
                }
        val verticalBox =
            CheckBox(this).apply {
                setTextColor(Color.WHITE)
                isChecked = ctlPrefs.getBoolean(ControllerPrefs.VERTICAL, false)
                text = if (isChecked) "Vertical (portrait)" else "Horizontal (landscape)"
                setOnCheckedChangeListener { _, on ->
                    text = if (on) "Vertical (portrait)" else "Horizontal (landscape)"
                    ctlPrefs.edit().putBoolean(ControllerPrefs.VERTICAL, on).apply()
                    ControllerSender.vertical = on
                    // IMU has no origin: the way the phone is held changes, so take a new heading
                    // zero (origin / cloud anchor keep their origin)
                    if (Tracking.mode == Tracking.MODE_IMU) Tracking.reset()
                }
            }

        // ---- the tracking page
        val box =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(label("Mode"))
                addView(modeSpinner)
                addView(cloud) // the extra settings of the cloud anchor mode
                addView(status)
                addView(label("World offset in meters (applies to every mode)"))
                addView(offsetRow(0, "X"))
                addView(offsetRow(1, "Y"))
                addView(offsetRow(2, "Z"))
                addView(label("Vertical pitch offset (default -90)"))
                addView(pitchEdit)
                addView(verticalBox)
            }

        cloudBox = cloud
        cloudIdEdit = idEdit
        statusText = status

        tabPages[0].addView(box)
    }

    // ------------------------------------------------------------------ controllers / trackers
    // The glassvr driver (runs next to ALVR, not part of it). Buttons are drawn on this screen by
    // ControllerOverlay, packets are sent by ControllerSender.

    private fun loadControllerSettings() {
        ControllerSender.packetFormat =
            ctlPrefs.getString(ControllerPrefs.PACKET_FORMAT, "touch") ?: "touch"
        ControllerSender.vertical = ctlPrefs.getBoolean(ControllerPrefs.VERTICAL, false)
        ControllerSender.pitchOffset = ctlPrefs.getFloat(ControllerPrefs.PITCH, -90f).toDouble()
    }

    private fun startControllerStreaming() {
        loadControllerSettings()
        Tracking.setControllerActive(true)
        val ip = ctlPrefs.getString(ControllerPrefs.IP, "255.255.255.255") ?: "255.255.255.255"
        val port = ctlPrefs.getString(ControllerPrefs.PORT, "9001")?.toIntOrNull() ?: 9001
        ControllerSender.start(ip, port)
    }

    private fun stopControllerStreaming() {
        ControllerSender.stop()
        Tracking.setControllerActive(false)
    }

    private fun addControllerControls() {
        val formats = ControllerSender.packetFormats
        val layouts = ControllerLayouts.names

        val streamBox =
            check("Enable", ctlPrefs.getBoolean(ControllerPrefs.STREAMING, false)) { on ->
                ctlPrefs.edit().putBoolean(ControllerPrefs.STREAMING, on).apply()
                if (on) {
                    // the camera is only needed outside IMU mode
                    if (Tracking.mode != Tracking.MODE_IMU) requestCameraIfNeeded()
                    startControllerStreaming()
                } else {
                    stopControllerStreaming()
                }
                refreshTrackingUi()
            }

        val ipEdit =
            field(
                ctlPrefs.getString(ControllerPrefs.IP, "255.255.255.255") ?: "255.255.255.255",
                InputType.TYPE_CLASS_TEXT) {
                    ctlPrefs.edit().putString(ControllerPrefs.IP, it.trim()).apply()
                }
        val portEdit =
            field(
                ctlPrefs.getString(ControllerPrefs.PORT, "9001") ?: "9001",
                InputType.TYPE_CLASS_NUMBER) {
                    ctlPrefs.edit().putString(ControllerPrefs.PORT, it.trim()).apply()
                }

        // layout and packet format are separate, any layout can be sent as any format
        val packetBox =
            combo(
                formats,
                formats.indexOf(ctlPrefs.getString(ControllerPrefs.PACKET_FORMAT, "touch"))) {
                    position ->
                    ControllerSender.packetFormat = formats[position]
                    ctlPrefs
                        .edit()
                        .putString(ControllerPrefs.PACKET_FORMAT, formats[position])
                        .apply()
                }
        packetSpinner = packetBox

        val layoutBox =
            combo(layouts, layouts.indexOf(ctlPrefs.getString(ControllerPrefs.LAYOUT, "none"))) {
                position ->
                val name = layouts[position]
                val overlay = controllerOverlay
                if (overlay != null) {
                    val dm = resources.displayMetrics
                    val w = if (overlay.width > 0) overlay.width else dm.widthPixels
                    val h = if (overlay.height > 0) overlay.height else dm.heightPixels
                    ControllerLayouts.apply(ctlPrefs, name, w.toFloat(), h.toFloat(), dm.density)
                    overlay.rebuild()
                }
                // like the original app: a layout named after a controller also picks its format
                val format = formats.indexOf(name)
                if (format >= 0) packetBox.setSelection(format)
            }

        val editBox =
            check("Edit layout (drag, resize, hide)", false) { on ->
                controllerOverlay?.editMode = on
            }
        val flipButton =
            Button(this).apply {
                text = "Flip layout left / right"
                setOnClickListener {
                    val overlay = controllerOverlay ?: return@setOnClickListener
                    ControllerLayouts.flipHorizontal(
                        ctlPrefs, overlay.width.toFloat(), resources.displayMetrics.density)
                    overlay.rebuild()
                }
            }
        val hint =
            TextView(this).apply {
                setTextColor(0xFFFFB74D.toInt())
                setPadding(0, dp(4), 0, 0)
            }
        ctlHint = hint

        val section =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(label("glassvr driver (controllers / trackers, runs next to ALVR)"))
                addView(streamBox)
                addView(hint)
                addView(label("Driver IP (applies when streaming is switched on)"))
                addView(ipEdit)
                addView(label("Driver port (also listens for RESET)"))
                addView(portEdit)
                addView(label("Layout"))
                addView(layoutBox)
                addView(label("Packet format"))
                addView(packetBox)
                addView(editBox)
                addView(flipButton)
            }
        tabPages[2].addView(section)
    }

    private fun refreshTrackingUi() {
        val statusView = statusText ?: return
        val phase = Tracking.cloudPhase
        val text = buildString {
            append("Status: ").append(Tracking.status)
            if (phase == Tracking.CloudPhase.SCANNING) {
                append("\nMove the phone around the room, then press Upload.")
                append("\nFeatures: ${Tracking.pointCount} / ${Tracking.MAX_SCAN_POINTS}")
            }
        }
        statusView.text = text
        previewStatus?.text = text
        previewUpload?.isEnabled = phase == Tracking.CloudPhase.SCANNING
        val edit = cloudIdEdit
        if (edit != null && edit.text.toString() != Tracking.cloudId) {
            edit.setText(Tracking.cloudId)
        }
        ctlHint?.text =
            if (ControllerSender.isRunning && Tracking.mode == Tracking.MODE_IMU) {
                "IMU: rotation only, position stays at 0. Reset zeroes the heading."
            } else {
                ""
            }
        setPreview(Tracking.previewWanted)
    }

    // Camera overlay on top of everything: camera image, scanned features as green dots and the
    // Upload / Cancel buttons. It is created when a scan (or a re-sync) starts and removed when it
    // ends, the camera is only on while it is visible.
    private fun setPreview(on: Boolean) {
        if (on && previewOverlay == null) {
            val cameraView =
                SurfaceView(this).apply {
                    holder.setFormat(PixelFormat.RGBA_8888)
                    holder.addCallback(
                        object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {}

                            override fun surfaceChanged(
                                holder: SurfaceHolder,
                                format: Int,
                                width: Int,
                                height: Int
                            ) {
                                Tracking.setPreviewSurface(holder.surface, width, height)
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                Tracking.setPreviewSurface(null, 0, 0)
                            }
                        })
                }
            val status =
                TextView(this).apply {
                    setTextColor(Color.WHITE)
                    textSize = 14f
                }
            val upload =
                Button(this).apply {
                    text = "Upload"
                    setOnClickListener {
                        Tracking.uploadCloudAnchor()
                        refreshTrackingUi()
                    }
                }
            val cancel =
                Button(this).apply {
                    text = "Cancel"
                    setOnClickListener {
                        Tracking.cancelCloud()
                        refreshTrackingUi()
                    }
                }
            val row =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(
                        upload,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(
                        cancel,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
            val bar =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(0xB3000000.toInt())
                    setPadding(dp(12), dp(8), dp(12), dp(12))
                    addView(status)
                    addView(row)
                }
            val overlay =
                FrameLayout(this).apply {
                    setBackgroundColor(Color.BLACK)
                    addView(
                        cameraView,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT))
                    addView(
                        bar,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM))
                }
            addContentView(
                overlay,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            previewOverlay = overlay
            previewStatus = status
            previewUpload = upload
            upload.isEnabled = Tracking.cloudPhase == Tracking.CloudPhase.SCANNING
            status.text = statusText?.text
        } else if (!on && previewOverlay != null) {
            Tracking.setPreviewSurface(null, 0, 0) // let go of the camera surface first
            (previewOverlay?.parent as? ViewGroup)?.removeView(previewOverlay)
            previewOverlay = null
            previewStatus = null
            previewUpload = null
        }
    }

    fun btOnClickALVRStreamer(view: View) {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        // Save choice after first open. alvr_server as boolean
        if (prefs.getBoolean("remember", false))
            prefs.edit().putBoolean("alvr_server", true).apply()

        val intent = Intent(this, ALVRActivity::class.java)
        startActivity(intent)
    }

    fun btOnClickPVRStreamer(view: View) {
        // Check if SYSTEM ABI supports other than x86_64 ABI, since libGVR has no support for
        // x86_64
        if (Build.SUPPORTED_ABIS.contains("x86") ||
            Build.SUPPORTED_ABIS.contains("arm64-v8a") ||
            Build.SUPPORTED_ABIS.contains("armeabi-v7a")) {
            val prefs = getSharedPreferences("prefs", MODE_PRIVATE)

            if (prefs.getBoolean("remember", false))
                prefs.edit().putBoolean("alvr_server", false).apply()

            val intent = Intent(this, MainActivity::class.java)
            startActivity(intent)
        } else {
            Toast.makeText(
                    this,
                    "Your device ONLY supports x86_64 ABI, which is not supported by GoogleVR",
                    Toast.LENGTH_LONG)
                .show()
        }
    }
}
