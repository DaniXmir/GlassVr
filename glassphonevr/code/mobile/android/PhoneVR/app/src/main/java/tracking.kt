package viritualisres.phonevr

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.core.content.ContextCompat
import com.google.ar.core.Anchor
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * All head / device tracking. alvr_main.cpp (getPose()) reads the headset pose, ControllerSender
 * reads the controller pose.
 *
 * Modes (hot swappable, saved as int "tracking_mode" in the "prefs" SharedPreferences):
 * - IMU: original PhoneVR rotation from the Cardboard head tracker, position 0 0 0.
 * - ORIGIN: ARCore pose (position + rotation) relative to an origin made at the first tracked pose.
 *   reset() makes a new origin.
 * - CLOUD_ANCHOR: same as ORIGIN, but the origin is a shared ARCore Cloud Anchor. Scan/host it with
 *   hostCloudAnchor() + uploadCloudAnchor(), every phone resolves the same cloud id.
 *
 * Controller / tracker mode (glassvr driver) works in all three modes. In IMU mode the pose comes
 * from the phone's rotation sensor (no camera, no ARCore), position stays 0. The rotation is put in
 * the same frame as ARCore's raw camera.pose (the camera sensor frame, which is the phone body
 * frame turned about the screen normal by the camera's SENSOR_ORIENTATION, world y up), so the
 * pitch offset and the vertical / horizontal toggle of ControllerSender behave the same in every
 * mode. reset() zeroes the heading.
 *
 * Gravity: the origin is always gravity aligned, only its heading (yaw) comes from the phone or the
 * cloud anchor. Pitch and roll of the phone are never baked into the origin, so it does not matter
 * if the phone was vertical or horizontal when it was reset or scanned.
 *
 * A position offset (meters, prefs "offset_x/y/z") is added in every mode.
 *
 * ARCore runs on ONE thread with ONE EGL context for the whole life of the app (switching GL
 * contexts under a running session breaks the camera image and tracking). The scan preview is just
 * a second render target (the SurfaceView of InitActivity) for that same context.
 *
 * Lifecycle: Tracking.start(this) in onResume, Tracking.stop() in onPause.
 */
object Tracking {
    const val MODE_IMU = 0
    const val MODE_ORIGIN = 1
    const val MODE_CLOUD_ANCHOR = 2

    enum class CloudPhase {
        IDLE,
        SCANNING,
        UPLOADING
    }

    private const val TAG = "PVR-Tracking"
    const val MAX_SCAN_POINTS = 12000 // features kept and drawn while scanning
    private const val CLOUD_TTL_DAYS = 69
    private const val GL_TEXTURE_EXTERNAL_OES = 0x8D65
    private const val ERROR_SHOW_AFTER = 5 // steps in a row before an AR error is shown
    private const val HALF_SQRT2 = 0.7071067811865476
    private val OFFSET_KEYS = arrayOf("offset_x", "offset_y", "offset_z")

    // ENU (x east, y north, z up) -> ARCore world (x east, y up, z south): rotation of -90 deg
    // around x. Quaternion order everywhere in the IMU code: w x y z.
    private val Q_WORLD = doubleArrayOf(HALF_SQRT2, -HALF_SQRT2, 0.0, 0.0)

    // Rotation about the screen normal that takes the phone body frame to ARCore's camera.pose
    // frame (the camera sensor is mounted rotated, usually by 90 degrees). If the result is turned
    // the wrong way, flip this sign.
    private const val IMU_SENSOR_SIGN = -1.0

    private const val BG_VERTEX =
        """
        attribute vec4 a_Position;
        attribute vec2 a_TexCoord;
        varying vec2 v_TexCoord;
        void main() {
            gl_Position = a_Position;
            v_TexCoord = a_TexCoord;
        }
        """
    private const val BG_FRAGMENT =
        """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 v_TexCoord;
        uniform samplerExternalOES u_Texture;
        void main() {
            gl_FragColor = texture2D(u_Texture, v_TexCoord);
        }
        """
    private const val POINT_VERTEX =
        """
        uniform mat4 u_MVP;
        attribute vec3 a_Position;
        void main() {
            gl_Position = u_MVP * vec4(a_Position, 1.0);
            gl_PointSize = 12.0;
        }
        """
    private const val POINT_FRAGMENT =
        """
        precision mediump float;
        void main() {
            gl_FragColor = vec4(0.1, 1.0, 0.2, 1.0);
        }
        """

    init {
        System.loadLibrary("native-lib-alvr")
    }

    // ---------------------------------------------------------------- state the UI can read

    @Volatile
    var mode = MODE_IMU
        private set

    @Volatile
    var cloudId = ""
        private set

    @Volatile
    var cloudPhase = CloudPhase.IDLE
        private set

    @Volatile
    var pointCount = 0
        private set

    @Volatile
    var status = "idle"
        private set

    /** Called on the main thread when status, phase, point count or cloud id change. */
    @Volatile var onChanged: (() -> Unit)? = null

    /** True while InitActivity should show the camera preview with the scanned green dots. */
    val previewWanted: Boolean
        get() = mode == MODE_CLOUD_ANCHOR && cloudPhase != CloudPhase.IDLE

    // ---------------------------------------------------------------- internals

    private val mainHandler = Handler(Looper.getMainLooper())
    private val glLock = Any() // guards the ARCore session + everything the AR thread touches
    private val stateLock = Any() // guards pose/poseValid/offsets that go to native
    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null
    @Volatile private var active = false
    @Volatile private var streaming = false // true while ALVRActivity is the screen
    @Volatile private var controllerActive = false // controller / tracker mode (glassvr driver)

    // IMU controller mode: rotation sensor, no camera. Listener runs on the main thread.
    private val imuLock = Any() // guards imuSensorOn / sensorManager (register / unregister)
    private var sensorManager: SensorManager? = null
    private var imuSensorOn = false
    @Volatile private var imuValid = false
    @Volatile private var imuRecenter = true // next sensor sample becomes the new heading zero
    private var imuYaw0 = 0.0 // heading zero (rad), only touched by the listener
    private val imuQuat = doubleArrayOf(1.0, 0.0, 0.0, 0.0) // w x y z, guarded by stateLock

    // body frame -> camera.pose frame (rotation about the screen normal), set when the sensor
    // starts
    @Volatile private var imuSensorQuat = doubleArrayOf(1.0, 0.0, 0.0, 0.0) // w x y z

    private val offsets = doubleArrayOf(0.0, 0.0, 0.0)
    private val pose = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 1f) // px py pz qx qy qz qw
    private var poseValid = false

    // the one AR thread and its one EGL context (pbuffer for headless, window surface for preview)
    private var arThread: Thread? = null
    @Volatile private var arRunning = true
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var cameraTexture = 0

    // scan preview: the SurfaceView of InitActivity hands its surface over with setPreviewSurface()
    private val previewSync = Any()
    private var requestedSurface: Surface? = null
    private var requestedW = 0
    private var requestedH = 0
    @Volatile private var previewVersion = 0
    @Volatile private var boundVersion = 0
    @Volatile private var previewAttached = false
    private var previewW = 0
    private var previewH = 0

    private var session: Session? = null
    private var sessionPaused = true
    private var arFailed = false
    private var geometryDirty = true
    private var configDirty = true
    private var lastFrameTs = 0L
    private var lastRotation = -1
    private var loopCount = 0L
    private var frames = 0L
    private var consecutiveErrors = 0
    private var latestFrame: Frame? = null

    @Volatile private var originAnchor: Anchor? = null
    @Volatile private var pendingCloudAnchor: Anchor? = null
    @Volatile private var clearOriginRequested = false
    @Volatile private var dropPendingRequested = false
    @Volatile private var cloudHostRequested = false
    @Volatile private var cloudUploadRequested = false
    @Volatile private var cloudResolveRequested = false
    @Volatile private var cloudBusy = false
    @Volatile private var cloudNextTryMs = 0L
    @Volatile private var cloudScanEpoch = 0
    @Volatile
    private var opGeneration = 0 // answers of cancelled / replaced cloud calls are ignored

    // scanned features (id -> slot) and their positions, drawn as green dots in the preview
    private var scanEpoch = 0
    private val scanIndex = HashMap<Int, Int>()
    private var scanCount = 0
    private val scanPositions: FloatBuffer =
        ByteBuffer.allocateDirect(MAX_SCAN_POINTS * 3 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
    private var matricesValid = false
    private val viewMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)
    private var bgProgram = 0
    private var bgPosLoc = 0
    private var bgTexCoordLoc = 0
    private var bgTexLoc = 0
    private var ptProgram = 0
    private var ptPosLoc = 0
    private var ptMvpLoc = 0
    private val quadCoords = directFloats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val quadTexCoords = directFloats(FloatArray(8))

    /** True while there is cloud anchor work (scan, upload, resolve) that needs the camera. */
    private val cloudWorkPending: Boolean
        get() =
            mode == MODE_CLOUD_ANCHOR &&
                (cloudPhase != CloudPhase.IDLE ||
                    cloudHostRequested ||
                    cloudResolveRequested ||
                    cloudBusy ||
                    pendingCloudAnchor != null)

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
            when (key) {
                "tracking_mode" -> applyMode(p.getInt("tracking_mode", MODE_IMU))
                "offset_x",
                "offset_y",
                "offset_z" -> {
                    loadOffsets(p)
                    pushNative()
                }
            }
        }

    @JvmStatic
    private external fun nativeSetState(
        mode: Int,
        valid: Boolean,
        px: Float,
        py: Float,
        pz: Float,
        qx: Float,
        qy: Float,
        qz: Float,
        qw: Float,
        ox: Float,
        oy: Float,
        oz: Float
    )

    private fun pushNative() {
        synchronized(stateLock) {
            nativeSetState(
                mode,
                poseValid,
                pose[0],
                pose[1],
                pose[2],
                pose[3],
                pose[4],
                pose[5],
                pose[6],
                offsets[0].toFloat(),
                offsets[1].toFloat(),
                offsets[2].toFloat())
        }
    }

    private fun loadOffsets(p: SharedPreferences) {
        synchronized(stateLock) {
            for (i in 0..2) offsets[i] = p.getFloat(OFFSET_KEYS[i], 0f).toDouble()
        }
    }

    private fun notifyChanged() {
        mainHandler.post { onChanged?.invoke() }
    }

    private fun setStatus(s: String) {
        if (s == status) return
        Log.d(TAG, s)
        status = s
        notifyChanged()
    }

    // ---------------------------------------------------------------- IMU controller mode

    private fun qmul(a: DoubleArray, b: DoubleArray) =
        doubleArrayOf(
            a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
            a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
            a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
            a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0])

    // Heading (yaw) of the phone, same rule as headingRad(): where the back camera points, and when
    // that is (almost) straight up or down, the top of the screen instead. x y z w are the phone
    // body -> ARCore world rotation.
    private fun imuHeading(w: Double, x: Double, y: Double, z: Double): Double {
        // body z axis (out of the screen), the camera looks along -z
        var hx = 2 * (x * z + w * y)
        var hz = 1 - 2 * (x * x + y * y)
        if (Math.hypot(hx, hz) < 0.3) {
            // top of the screen in body axes depends on how the screen is rotated
            val bodyX0 = 1 - 2 * (y * y + z * z)
            val bodyX2 = 2 * (x * z - w * y)
            val bodyY0 = 2 * (x * y - w * z)
            val bodyY2 = 2 * (y * z + w * x)
            val up0: Double
            val up2: Double
            when (displayRotation()) {
                Surface.ROTATION_90 -> {
                    up0 = bodyX0
                    up2 = bodyX2
                }
                Surface.ROTATION_180 -> {
                    up0 = -bodyY0
                    up2 = -bodyY2
                }
                Surface.ROTATION_270 -> {
                    up0 = -bodyX0
                    up2 = -bodyX2
                }
                else -> {
                    up0 = bodyY0
                    up2 = bodyY2
                }
            }
            hx = -up0
            hz = -up2
        }
        return if (Math.hypot(hx, hz) < 1e-3) 0.0 else Math.atan2(hx, hz)
    }

    private val imuListener =
        object : SensorEventListener {
            private val q = FloatArray(4)

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

            override fun onSensorChanged(event: SensorEvent) {
                // phone body (x right, y top, z out of the screen) -> ENU, order w x y z.
                SensorManager.getQuaternionFromVector(q, event.values)
                val dev =
                    qmul(
                        Q_WORLD,
                        doubleArrayOf(
                            q[0].toDouble(), q[1].toDouble(), q[2].toDouble(), q[3].toDouble()))

                if (imuRecenter) {
                    imuYaw0 = imuHeading(dev[0], dev[1], dev[2], dev[3])
                    imuRecenter = false
                }
                // remove the heading zero: rotate the world around y by -yaw0
                val half = -imuYaw0 / 2.0
                val out = qmul(doubleArrayOf(Math.cos(half), 0.0, Math.sin(half), 0.0), dev)
                // body frame -> camera.pose frame (rotation about the screen normal, local axes)
                val cam = qmul(out, imuSensorQuat)
                synchronized(stateLock) {
                    for (i in 0..3) imuQuat[i] = cam[i]
                    imuValid = true
                }
            }
        }

    // body -> camera.pose frame, from the back camera's SENSOR_ORIENTATION (90 on most phones)
    private fun sensorFrameQuat(): DoubleArray {
        var deg = 90
        try {
            val cm = appContext?.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (cm != null) {
                for (id in cm.cameraIdList) {
                    val c = cm.getCameraCharacteristics(id)
                    if (c.get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK) {
                        deg = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "sensor orientation unavailable, assuming 90", e)
        }
        val half = Math.toRadians(deg.toDouble()) * IMU_SENSOR_SIGN / 2.0
        return doubleArrayOf(Math.cos(half), 0.0, 0.0, Math.sin(half))
    }

    /** The sensor runs only while tracking is active + IMU mode + controller streaming. */
    private fun updateImuSensor() {
        synchronized(imuLock) {
            val want = active && mode == MODE_IMU && controllerActive
            if (want == imuSensorOn) return
            val sm =
                sensorManager
                    ?: (appContext?.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                        ?.also { sensorManager = it }
                        ?: return
            if (want) {
                val sensor =
                    sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                        ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                if (sensor == null) {
                    setStatus("no rotation sensor on this phone")
                    return
                }
                imuSensorQuat = sensorFrameQuat()
                imuRecenter = true // streaming just started: this heading is zero
                imuValid = false
                imuSensorOn = sm.registerListener(imuListener, sensor, 5000, mainHandler) // ~200 Hz
                if (!imuSensorOn) setStatus("could not start the rotation sensor")
            } else {
                sm.unregisterListener(imuListener)
                imuSensorOn = false
                imuValid = false
            }
        }
    }

    // ---------------------------------------------------------------- lifecycle / settings

    /** Reads the saved settings and starts tracking. Safe to call repeatedly. */
    @JvmStatic
    fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        streaming = context is ALVRActivity
        val p = app.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        prefs = p
        loadOffsets(p)
        cloudId = p.getString("cloud_id", "") ?: ""
        applyMode(p.getInt("tracking_mode", MODE_IMU))
        p.registerOnSharedPreferenceChangeListener(prefsListener)
        active = true
        arFailed = false
        geometryDirty = true
        lastFrameTs = 0L
        pushNative()
        updateImuSensor()
        startArThread()
        notifyChanged()
    }

    /**
     * Stops tracking and releases the camera. The session, its anchors and the AR thread (with its
     * EGL context) are kept, so nothing has to be rebuilt when tracking starts again.
     */
    @JvmStatic
    fun stop() {
        active = false
        updateImuSensor()
        prefs?.unregisterOnSharedPreferenceChangeListener(prefsListener)
        pauseSession()
    }

    @JvmStatic
    fun pauseSession() {
        synchronized(glLock) { pauseSessionLocked() }
    }

    private fun pauseSessionLocked() {
        if (sessionPaused) return
        try {
            session?.pause()
        } catch (e: Exception) {
            Log.w(TAG, "pause failed", e)
        }
        sessionPaused = true
    }

    /** Hot swap: takes effect on the next frame, nothing needs to be restarted. */
    @JvmStatic
    fun setMode(newMode: Int) {
        prefs?.edit()?.putInt("tracking_mode", newMode)?.apply()
        applyMode(newMode)
    }

    private fun applyMode(newMode: Int) {
        if (newMode == mode) return
        mode = newMode
        arFailed = false
        configDirty = true
        clearOriginRequested = true // every mode builds its own origin
        if (newMode == MODE_CLOUD_ANCHOR) {
            if (cloudId.isNotEmpty()) cloudResolveRequested = true
        } else {
            cloudHostRequested = false
            cloudUploadRequested = false
            cloudResolveRequested = false
            cloudBusy = false
            opGeneration++
            cloudPhase = CloudPhase.IDLE
        }
        synchronized(stateLock) { poseValid = false }
        pushNative()
        setStatus(
            when (newMode) {
                MODE_ORIGIN -> "origin mode"
                MODE_CLOUD_ANCHOR -> "cloud anchor mode"
                else -> "imu mode"
            })
        updateImuSensor()
        notifyChanged()
    }

    @JvmStatic fun getOffset(axis: Int): Double = offsets[axis]

    /** Meters, added to the position in every mode. axis: 0 = x, 1 = y, 2 = z. */
    @JvmStatic
    fun setOffset(axis: Int, value: Double) {
        if (axis !in 0..2) return
        synchronized(stateLock) { offsets[axis] = value }
        prefs?.edit()?.putFloat(OFFSET_KEYS[axis], value.toFloat())?.apply()
        pushNative()
    }

    /**
     * Controller / tracker mode (the glassvr driver, ControllerSender). In origin / cloud anchor
     * mode it keeps the camera on while InitActivity is open and uses the raw camera pose (fixed to
     * the phone body, so it does not care how the screen is rotated). In IMU mode it uses the
     * rotation sensor instead (same frame, rotation only, no camera).
     */
    @JvmStatic
    fun setControllerActive(on: Boolean) {
        if (controllerActive == on) return
        controllerActive = on
        clearOriginRequested = true // headset and controller poses use different frames
        synchronized(stateLock) { poseValid = false }
        updateImuSensor()
        notifyChanged()
    }

    /** Latest pose for the controller packets: tx ty tz qw qx qy qz. False until tracking. */
    @JvmStatic
    fun controllerPose(out: DoubleArray): Boolean {
        synchronized(stateLock) {
            if (mode == MODE_IMU) {
                out.fill(0.0) // position stays 0
                if (!imuValid) {
                    out[3] = 1.0
                    return false
                }
                out[3] = imuQuat[0] // qw
                out[4] = imuQuat[1] // qx
                out[5] = imuQuat[2] // qy
                out[6] = imuQuat[3] // qz
                return true
            }
            if (!poseValid) {
                out.fill(0.0)
                out[3] = 1.0
                return false
            }
            out[0] = pose[0].toDouble()
            out[1] = pose[1].toDouble()
            out[2] = pose[2].toDouble()
            out[3] = pose[6].toDouble() // qw
            out[4] = pose[3].toDouble() // qx
            out[5] = pose[4].toDouble() // qy
            out[6] = pose[5].toDouble() // qz
            return true
        }
    }

    /**
     * IMU: new heading zero (controller packets only). ORIGIN: new origin at the next tracked pose.
     * CLOUD_ANCHOR: resolve the cloud id again.
     */
    @JvmStatic
    fun reset() {
        when (mode) {
            MODE_ORIGIN -> clearOriginRequested = true
            MODE_CLOUD_ANCHOR -> {
                if (cloudId.isEmpty()) {
                    setStatus("no cloud anchor yet, press New scan on one phone")
                } else {
                    cloudNextTryMs = 0L
                    cloudResolveRequested = true
                    notifyChanged()
                }
            }
            else -> imuRecenter = true // IMU: the next sensor sample becomes heading zero
        }
    }

    // ---------------------------------------------------------------- cloud anchor controls

    @JvmStatic
    fun setCloudId(id: String) {
        if (id == cloudId) return
        cloudId = id
        prefs?.edit()?.putString("cloud_id", id)?.apply()
        notifyChanged()
    }

    /** Resolve the current cloud id again. */
    @JvmStatic
    fun resync() {
        reset()
    }

    @JvmStatic
    fun hostCloudAnchor() {
        if (mode != MODE_CLOUD_ANCHOR) {
            setStatus("switch the tracking mode to cloud anchor first")
            return
        }
        // a resolve that is still waiting must not block the scan (its answer is ignored)
        opGeneration++
        cloudBusy = false
        cloudScanEpoch++
        clearOriginRequested = true
        cloudResolveRequested = false
        cloudUploadRequested = false
        cloudHostRequested = true
        pointCount = 0
        cloudPhase = CloudPhase.SCANNING
        setStatus("cool room you got there ;P")
        notifyChanged()
    }

    @JvmStatic
    fun uploadCloudAnchor() {
        if (cloudPhase != CloudPhase.SCANNING) return
        cloudUploadRequested = true
        setStatus("upload requested, uploading as soon as tracking is ready")
    }

    @JvmStatic
    fun cancelCloud() {
        if (cloudPhase == CloudPhase.UPLOADING) return
        opGeneration++
        cloudBusy = false
        cloudHostRequested = false
        cloudUploadRequested = false
        cloudResolveRequested = false
        dropPendingRequested = true
        cloudPhase = CloudPhase.IDLE
        setStatus("cancelled")
        notifyChanged()
    }

    private fun onCloudHosted(id: String) {
        setCloudId(id)
        setStatus("hosted, id saved (use the same id on the other phones)")
    }

    // Kept so old renderer hook lines still compile. They do nothing, ARCore has its own thread.
    @JvmStatic fun onGlSurfaceCreated() {}

    @JvmStatic fun onGlSurfaceChanged(width: Int, height: Int) {}

    @JvmStatic fun onGlFrame() {}

    // ---------------------------------------------------------------- scan preview surface

    /**
     * The SurfaceView of the scan overlay. Pass null when it goes away. Returns after the AR thread
     * has let go of the old surface, so it is safe to call from surfaceDestroyed().
     */
    @JvmStatic
    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        val version: Int
        synchronized(previewSync) {
            requestedSurface = surface
            requestedW = width
            requestedH = height
            previewVersion++
            version = previewVersion
        }
        val deadline = System.currentTimeMillis() + 500
        while (boundVersion != version &&
            System.currentTimeMillis() < deadline &&
            arThread?.isAlive == true) {
            try {
                Thread.sleep(10)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    // runs on the AR thread: (re)creates the EGL window surface for the preview
    private fun updatePreviewBinding() {
        val version: Int
        val surface: Surface?
        val w: Int
        val h: Int
        synchronized(previewSync) {
            version = previewVersion
            surface = requestedSurface
            w = requestedW
            h = requestedH
        }
        if (version == boundVersion) return

        // back to the pbuffer, then the old window surface can go
        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
        if (windowSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
        }
        previewAttached = false
        if (surface != null && surface.isValid) {
            val ws =
                EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (ws == EGL14.EGL_NO_SURFACE) {
                setStatus("camera preview failed (no EGL surface)")
            } else if (!EGL14.eglMakeCurrent(eglDisplay, ws, ws, eglContext)) {
                EGL14.eglDestroySurface(eglDisplay, ws)
                setStatus("camera preview failed (eglMakeCurrent)")
            } else {
                windowSurface = ws
                previewW = w
                previewH = h
                previewAttached = true
                geometryDirty = true
                matricesValid = false
            }
        }
        boundVersion = version
    }

    // draws the camera image and the scanned features into the preview surface
    private fun renderPreview() {
        if (!previewAttached || windowSurface == EGL14.EGL_NO_SURFACE) return
        val arFrame = latestFrame ?: return
        GLES20.glViewport(0, 0, previewW, previewH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        drawBackground(arFrame)
        drawScanPoints()
        EGL14.eglSwapBuffers(eglDisplay, windowSurface)
    }

    // ---------------------------------------------------------------- AR thread

    private fun startArThread() {
        if (arThread?.isAlive == true) return
        arRunning = true
        arThread = Thread({ arLoop() }, "PVR-Tracking").also { it.start() }
    }

    private fun arLoop() {
        try {
            initEgl()
            createCameraTexture()
            try {
                buildPrograms()
            } catch (e: Exception) {
                Log.w(TAG, "preview shaders failed", e)
                setStatus("camera preview unavailable (shaders)")
            }
            while (arRunning) {
                var failed = false
                synchronized(glLock) {
                    try {
                        updatePreviewBinding()
                        frame()
                        renderPreview()
                        consecutiveErrors = 0
                    } catch (e: Exception) {
                        failed = true
                        consecutiveErrors++
                        if (consecutiveErrors == 1) Log.w(TAG, "AR step failed", e)
                        // a one off glitch is not worth showing, only errors that keep coming
                        if (consecutiveErrors >= ERROR_SHOW_AFTER) {
                            setStatus("AR error: ${e.javaClass.simpleName}")
                        }
                    }
                }
                Thread.sleep(
                    when {
                        failed -> 100L
                        previewAttached -> 1L // the buffer swap already waits for the screen
                        shouldRunAr() -> 8L
                        else -> 100L
                    })
            }
        } catch (e: InterruptedException) {
            // thread is being stopped
        } catch (e: Exception) {
            Log.w(TAG, "AR thread failed", e)
            setStatus("AR thread failed: ${e.javaClass.simpleName}")
        }
    }

    private fun shouldRunAr(): Boolean =
        active &&
            mode != MODE_IMU &&
            (streaming ||
                previewAttached ||
                controllerActive ||
                (mode == MODE_CLOUD_ANCHOR && cloudWorkPending))

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("eglInitialize failed")
        val configAttribs =
            intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE,
                EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_PBUFFER_BIT or EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE,
                8,
                EGL14.EGL_GREEN_SIZE,
                8,
                EGL14.EGL_BLUE_SIZE,
                8,
                EGL14.EGL_ALPHA_SIZE,
                8,
                EGL14.EGL_NONE)
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        val config = configs[0] ?: error("no EGL config")
        eglConfig = config
        eglContext =
            EGL14.eglCreateContext(
                eglDisplay,
                config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0)
        pbufferSurface =
            EGL14.eglCreatePbufferSurface(
                eglDisplay,
                config,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0)
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            error("eglMakeCurrent failed")
        }
    }

    private fun createCameraTexture() {
        synchronized(glLock) {
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            cameraTexture = tex[0]
            GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, cameraTexture)
            GLES20.glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            try {
                session?.setCameraTextureName(cameraTexture)
            } catch (e: Exception) {
                Log.w(TAG, "setCameraTextureName failed", e)
            }
            geometryDirty = true
        }
    }

    private fun buildPrograms() {
        bgProgram = buildProgram(BG_VERTEX, BG_FRAGMENT)
        bgPosLoc = GLES20.glGetAttribLocation(bgProgram, "a_Position")
        bgTexCoordLoc = GLES20.glGetAttribLocation(bgProgram, "a_TexCoord")
        bgTexLoc = GLES20.glGetUniformLocation(bgProgram, "u_Texture")
        ptProgram = buildProgram(POINT_VERTEX, POINT_FRAGMENT)
        ptPosLoc = GLES20.glGetAttribLocation(ptProgram, "a_Position")
        ptMvpLoc = GLES20.glGetUniformLocation(ptProgram, "u_MVP")
    }

    // ---------------------------------------------------------------- one AR step

    private fun trackingStatus(): String =
        if (cloudPhase == CloudPhase.SCANNING) "cool room you got there ;P" else "tracking"

    private fun frame() {
        latestFrame = null
        handleRequests()
        if (!shouldRunAr()) {
            pauseSessionLocked()
            return
        }
        val s = ensureSession() ?: return
        if (configDirty) {
            configure(s)
            configDirty = false
        }
        if (sessionPaused) {
            s.resume()
            sessionPaused = false
        }
        // the screen can be rotated while the app runs, the camera image and the display
        // oriented pose have to follow
        if (++loopCount % 20L == 0L) {
            val rotation = displayRotation()
            if (rotation != lastRotation) {
                lastRotation = rotation
                geometryDirty = true
            }
        }
        if (geometryDirty) {
            applyDisplayGeometry(s)
            geometryDirty = false
        }

        val arFrame = s.update()
        latestFrame = arFrame
        val camera = arFrame.camera
        val tracking = camera.trackingState == TrackingState.TRACKING
        if (tracking && previewAttached) {
            camera.getViewMatrix(viewMatrix, 0)
            camera.getProjectionMatrix(projMatrix, 0, 0.1f, 100f)
            matricesValid = true
        }
        if (arFrame.timestamp == lastFrameTs) return // no new camera image yet
        lastFrameTs = arFrame.timestamp

        if (!tracking) {
            setStatus(
                "waiting for tracking (${camera.trackingState}, ${camera.trackingFailureReason})")
            return
        }
        // tracking is back, replace the old "waiting" message
        if (status.startsWith("waiting for tracking")) setStatus(trackingStatus())
        if (mode == MODE_CLOUD_ANCHOR && cloudPhase != CloudPhase.IDLE) countScanPoints(arFrame)

        // headset (ALVR): display oriented pose, axes follow the screen like a headset with the
        // phone in landscape. Controller / tracker mode: the raw camera pose, fixed to the phone
        // body so it does not care how the screen is rotated.
        val screenPose = camera.displayOrientedPose
        val head = if (controllerActive) camera.pose else screenPose
        // new origins are gravity aligned: only the heading (yaw) is taken from the phone
        val originSource = gravityAlignedPose(head, screenPose)
        if (mode == MODE_CLOUD_ANCHOR) {
            handleCloudOrigin(s, originSource)
        } else if (originAnchor == null) {
            originAnchor = s.createAnchor(originSource)
            setStatus("origin set")
        }

        val anchor = originAnchor ?: return
        // whatever tilt the anchor picked up, the origin frame stays gravity aligned
        val rel = yawOnly(anchor.pose).inverse().compose(head)
        synchronized(stateLock) {
            pose[0] = rel.tx()
            pose[1] = rel.ty()
            pose[2] = rel.tz()
            pose[3] = rel.qx()
            pose[4] = rel.qy()
            pose[5] = rel.qz()
            pose[6] = rel.qw()
            poseValid = true
        }
        pushNative()

        frames++
        if (frames % 150L == 0L) {
            Log.d(
                TAG,
                "frames=$frames mode=$mode pos=%.2f %.2f %.2f".format(pose[0], pose[1], pose[2]))
        }
    }

    private fun handleRequests() {
        if (clearOriginRequested) {
            clearOriginRequested = false
            originAnchor?.detach()
            originAnchor = null
            pendingCloudAnchor?.detach()
            pendingCloudAnchor = null
            synchronized(stateLock) { poseValid = false }
            pushNative()
        }
        if (dropPendingRequested) {
            dropPendingRequested = false
            pendingCloudAnchor?.detach()
            pendingCloudAnchor = null
        }
    }

    private fun ensureSession(): Session? {
        session?.let {
            return it
        }
        if (arFailed) return null
        val ctx = appContext ?: return null
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED) {
            setStatus("camera permission needed for this tracking mode")
            return null
        }
        return try {
            Session(ctx).also {
                session = it
                sessionPaused = true
                configDirty = true
                geometryDirty = true
                if (cameraTexture != 0) it.setCameraTextureName(cameraTexture)
            }
        } catch (e: Exception) {
            Log.w(TAG, "session failed", e)
            arFailed = true
            setStatus("ARCore unavailable: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun configure(s: Session) {
        val cfg = Config(s)
        cfg.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        cfg.cloudAnchorMode =
            if (mode == MODE_CLOUD_ANCHOR) Config.CloudAnchorMode.ENABLED
            else Config.CloudAnchorMode.DISABLED
        s.configure(cfg)
    }

    private fun displayRotation(): Int {
        val dm = appContext?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
    }

    @Suppress("DEPRECATION")
    private fun applyDisplayGeometry(s: Session) {
        val dm = appContext?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        lastRotation = display.rotation
        if (previewAttached && previewW > 0 && previewH > 0) {
            s.setDisplayGeometry(display.rotation, previewW, previewH)
        } else {
            val metrics = DisplayMetrics()
            display.getRealMetrics(metrics)
            s.setDisplayGeometry(display.rotation, metrics.widthPixels, metrics.heightPixels)
        }
    }

    // ---------------------------------------------------------------- gravity aligned origins

    // Heading (yaw around the up axis) from where the camera looks. When the camera looks (almost)
    // straight up or down that is not defined, then the top of the screen is used instead.
    private fun headingRad(head: Pose, screenPose: Pose): Double {
        val z = head.zAxis
        var hx = z[0].toDouble()
        var hz = z[2].toDouble()
        if (Math.hypot(hx, hz) < 0.3) {
            val y = screenPose.yAxis
            hx = -y[0].toDouble()
            hz = -y[2].toDouble()
        }
        return if (Math.hypot(hx, hz) < 1e-3) 0.0 else Math.atan2(hx, hz)
    }

    private fun yawPose(position: Pose, heading: Double): Pose {
        val half = heading / 2.0
        return Pose(
            floatArrayOf(position.tx(), position.ty(), position.tz()),
            floatArrayOf(0f, Math.sin(half).toFloat(), 0f, Math.cos(half).toFloat()))
    }

    /** Position of the phone, rotation = only its heading. Pitch and roll are dropped. */
    private fun gravityAlignedPose(head: Pose, screenPose: Pose): Pose =
        yawPose(head, headingRad(head, screenPose))

    /** The same pose without any tilt: same position, only the heading is kept. */
    private fun yawOnly(p: Pose): Pose {
        val z = p.zAxis
        val hx = z[0].toDouble()
        val hz = z[2].toDouble()
        if (Math.hypot(hx, hz) < 0.3) return p
        return yawPose(p, Math.atan2(hx, hz))
    }

    // ---------------------------------------------------------------- cloud anchor logic

    private fun countScanPoints(arFrame: Frame) {
        if (scanEpoch != cloudScanEpoch) {
            scanEpoch = cloudScanEpoch
            scanIndex.clear()
            scanCount = 0
        }
        val cloud = arFrame.acquirePointCloud()
        try {
            val pts = cloud.points // x y z confidence
            val ids = cloud.ids
            val n = pts.limit() / 4
            for (i in 0 until n) {
                if (pts.get(4 * i + 3) < 0.2f) continue
                val id = ids.get(i)
                var slot = scanIndex[id]
                if (slot == null) {
                    if (scanCount >= MAX_SCAN_POINTS) continue
                    slot = scanCount++
                    scanIndex[id] = slot
                }
                scanPositions.put(slot * 3, pts.get(4 * i))
                scanPositions.put(slot * 3 + 1, pts.get(4 * i + 1))
                scanPositions.put(slot * 3 + 2, pts.get(4 * i + 2))
            }
        } finally {
            cloud.close()
        }
        if (abs(scanCount - pointCount) >= 10) {
            pointCount = scanCount
            notifyChanged()
        }
    }

    private fun handleCloudOrigin(s: Session, originSource: Pose) {
        val resolved = pendingCloudAnchor
        if (resolved != null && resolved.trackingState == TrackingState.TRACKING) {
            originAnchor?.detach()
            originAnchor = resolved
            pendingCloudAnchor = null
            setStatus("synced")
        }
        if (cloudHostRequested) {
            hostOrigin(s, originSource)
        } else if (!cloudBusy &&
            cloudResolveRequested &&
            System.currentTimeMillis() >= cloudNextTryMs) {
            resolveOrigin(s)
        }
        if (originAnchor == null && !cloudHostRequested) {
            originAnchor = s.createAnchor(originSource)
        }
    }

    private fun hostOrigin(s: Session, originSource: Pose) {
        val local = originAnchor ?: s.createAnchor(originSource).also { originAnchor = it }
        if (!cloudUploadRequested) return
        cloudUploadRequested = false
        cloudBusy = true
        cloudHostRequested = false
        cloudPhase = CloudPhase.UPLOADING
        val generation = ++opGeneration
        setStatus("uploading anchor...")
        try {
            s.hostCloudAnchorAsync(local, CLOUD_TTL_DAYS) { id, state ->
                if (generation != opGeneration) return@hostCloudAnchorAsync
                cloudBusy = false
                cloudPhase = CloudPhase.IDLE
                if (state == Anchor.CloudAnchorState.SUCCESS) onCloudHosted(id)
                else setStatus("host failed: $state")
                notifyChanged()
            }
        } catch (e: Exception) {
            // for example the anchor is not tracked right now: back to scanning, press Upload again
            Log.w(TAG, "host failed", e)
            cloudBusy = false
            cloudPhase = CloudPhase.SCANNING
            cloudHostRequested = true
            setStatus("upload failed (${e.javaClass.simpleName}), keep scanning and try again")
        }
    }

    private fun resolveOrigin(s: Session) {
        val id = cloudId
        if (id.isEmpty()) {
            cloudResolveRequested = false
            return
        }
        cloudBusy = true
        cloudResolveRequested = false
        val generation = ++opGeneration
        setStatus("resolving...")
        try {
            s.resolveCloudAnchorAsync(id) { anchor, state ->
                if (generation != opGeneration) return@resolveCloudAnchorAsync
                cloudBusy = false
                when (state) {
                    Anchor.CloudAnchorState.SUCCESS -> {
                        pendingCloudAnchor?.detach()
                        pendingCloudAnchor = anchor
                        setStatus("resolved, waiting for tracking")
                    }
                    Anchor.CloudAnchorState.ERROR_RESOLVING_LOCALIZATION_NO_MATCH -> {
                        setStatus("look around, can't see the anchor area yet")
                        cloudNextTryMs = System.currentTimeMillis() + 2000
                        cloudResolveRequested = true
                    }
                    Anchor.CloudAnchorState.ERROR_CLOUD_ID_NOT_FOUND ->
                        setStatus("cloud id not found (probably expired, time to make a new scan!)")
                    else -> setStatus("resolve failed: $state")
                }
                notifyChanged()
            }
        } catch (e: Exception) {
            Log.w(TAG, "resolve failed", e)
            cloudBusy = false
            cloudResolveRequested = true
            cloudNextTryMs = System.currentTimeMillis() + 2000
            setStatus("resolve failed (${e.javaClass.simpleName}), trying again")
        }
    }

    // ---------------------------------------------------------------- drawing (preview only)

    private fun drawBackground(arFrame: Frame) {
        if (bgProgram == 0) return
        if (arFrame.hasDisplayGeometryChanged()) {
            quadCoords.position(0)
            quadTexCoords.position(0)
            arFrame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                quadCoords,
                Coordinates2d.TEXTURE_NORMALIZED,
                quadTexCoords)
        }
        if (arFrame.timestamp == 0L) return // no camera image yet
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glUseProgram(bgProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        GLES20.glUniform1i(bgTexLoc, 0)
        quadCoords.position(0)
        GLES20.glVertexAttribPointer(bgPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadCoords)
        quadTexCoords.position(0)
        GLES20.glVertexAttribPointer(bgTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)
        GLES20.glEnableVertexAttribArray(bgPosLoc)
        GLES20.glEnableVertexAttribArray(bgTexCoordLoc)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(bgPosLoc)
        GLES20.glDisableVertexAttribArray(bgTexCoordLoc)
    }

    private fun drawScanPoints() {
        if (ptProgram == 0 || !matricesValid || scanEpoch != cloudScanEpoch || scanCount == 0) {
            return
        }
        Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)
        GLES20.glUseProgram(ptProgram)
        GLES20.glUniformMatrix4fv(ptMvpLoc, 1, false, vpMatrix, 0)
        scanPositions.position(0)
        GLES20.glEnableVertexAttribArray(ptPosLoc)
        GLES20.glVertexAttribPointer(ptPosLoc, 3, GLES20.GL_FLOAT, false, 12, scanPositions)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, scanCount)
        GLES20.glDisableVertexAttribArray(ptPosLoc)
    }

    private fun directFloats(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }

    private fun loadShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("shader compile failed: $log")
        }
        return shader
    }

    private fun buildProgram(vertex: String, fragment: String): Int {
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, loadShader(GLES20.GL_VERTEX_SHADER, vertex))
        GLES20.glAttachShader(program, loadShader(GLES20.GL_FRAGMENT_SHADER, fragment))
        GLES20.glLinkProgram(program)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) error("program link failed: ${GLES20.glGetProgramInfoLog(program)}")
        return program
    }
}
