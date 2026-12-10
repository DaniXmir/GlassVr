package viritualisres.phonevr

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

const val CLICK_AT = 0.95
const val CAP_AT = 0.05

/** Keys of the "controller" SharedPreferences file (controller settings + layout positions). */
object ControllerPrefs {
    const val FILE = "controller"
    const val IP = "ip"
    const val PORT = "port"
    const val PACKET_FORMAT = "packet_format"
    const val VERTICAL = "vertical"
    const val PITCH = "pitch_offset"
    const val STREAMING = "streaming"
    const val LAYOUT = "layout"
}

/** Everything the on screen controls write and the packets are built from. */
class ControllerState {
    @Volatile var a = false
    @Volatile var b = false
    @Volatile var system = false
    @Volatile var select = false
    @Volatile var bumper = false
    @Volatile var yUp = false
    @Volatile var aDown = false
    @Volatile var xLeft = false
    @Volatile var bRight = false
    @Volatile var joyX = 0.0
    @Volatile var joyY = 0.0
    @Volatile var joyBtn = false
    @Volatile var touchX = 0.0
    @Volatile var touchY = 0.0
    @Volatile var touchForce = 0.0
    @Volatile var trigger = 0.0
    @Volatile var grip = false
    @Volatile var pinky = 0.0
    @Volatile var middle = 0.0
    @Volatile var ring = 0.0
    val flexions = DoubleArray(20)
    val splays = DoubleArray(5)
}

/**
 * Sends the controller / tracker UDP packets to the glassvr driver (not part of ALVR). Runs its own
 * thread while started. The pose comes from Tracking (ARCore, origin or cloud anchor mode), the
 * buttons from ControllerState.
 *
 * Packets (little endian, 3 ascii tag bytes first): ext, pos, rot, one controller packet (idx =
 * index, itc = touch, ive = vive, ifm = frame) and skl (skeletal).
 *
 * The packet format is independent from the on screen layout, any layout can be sent as any format.
 */
object ControllerSender {
    val state = ControllerState()
    val packetFormats = listOf("index", "touch", "vive", "frame")

    @Volatile var packetFormat = "touch"
    @Volatile var vertical = false
    @Volatile var pitchOffset = -90.0

    @Volatile private var resetFrames = 0
    @Volatile private var running = false
    @Volatile private var listenSocket: DatagramSocket? = null
    private var sendThread: Thread? = null
    private var listenThread: Thread? = null

    val isRunning: Boolean
        get() = running

    /** Reset button / "RESET" packet from the PC: new origin (or re-sync) + tell the driver. */
    @JvmStatic
    fun reset() {
        if (Tracking.mode != Tracking.MODE_CLOUD_ANCHOR) resetFrames = 10
        Tracking.reset()
    }

    fun start(ip: String, port: Int) {
        stop()
        running = true
        sendThread = Thread({ sendLoop(ip, port) }, "PVR-ControllerSend").also { it.start() }
        listenThread = Thread({ listenLoop(port) }, "PVR-ControllerListen").also { it.start() }
    }

    fun stop() {
        running = false
        listenSocket?.close()
        try {
            sendThread?.join(500)
            listenThread?.join(500)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        sendThread = null
        listenThread = null
    }

    // the driver (or anything on the PC) can send "RESET" to the same port
    private fun listenLoop(port: Int) {
        var socket: DatagramSocket? = null
        try {
            socket =
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(port))
                    soTimeout = 1000
                }
            listenSocket = socket
            val buffer = ByteArray(256)
            val packet = DatagramPacket(buffer, buffer.size)
            while (running) {
                try {
                    packet.length = buffer.size
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (msg == "RESET") reset()
                } catch (e: SocketTimeoutException) {
                    // just loop
                }
            }
        } catch (e: Exception) {
            // port busy or socket closed by stop(), nothing to do
        } finally {
            socket?.close()
            listenSocket = null
        }
    }

    private fun sendLoop(ip: String, port: Int) {
        var socket: DatagramSocket? = null
        try {
            val sock = DatagramSocket()
            socket = sock
            val address = InetAddress.getByName(ip)

            fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            val extBuffer = buffer(3 + 1)
            val posBuffer = buffer(3 + 24)
            val rotBuffer = buffer(3 + 32)
            val indexBuffer = buffer(3 + 12 + 8 * 8)
            val touchBuffer = buffer(3 + 8 + 4 * 8)
            val viveBuffer = buffer(3 + 6 + 3 * 8)
            val frameBuffer = buffer(3 + 20 + 4 * 8)
            val skeletalBuffer = buffer(3 + 25 * 8)

            fun send(b: ByteBuffer) {
                sock.send(DatagramPacket(b.array(), b.position(), address, port))
            }

            val s = sin(Math.PI / 4)
            val c = cos(Math.PI / 4)
            val pose = DoubleArray(7)
            val st = state

            while (running) {
                try {
                    Tracking.controllerPose(pose)
                    val tx = pose[0]
                    val ty = pose[1]
                    val tz = pose[2]
                    var qw = pose[3]
                    var qx = pose[4]
                    var qy = pose[5]
                    var qz = pose[6]
                    if (vertical) {
                        val r = quatMul(qw, qx, qy, qz, c, 0.0, 0.0, -s)
                        val pOff = Math.toRadians(pitchOffset)
                        val rOff = Math.toRadians(180.0)
                        val cp = cos(pOff * 0.5)
                        val sp = sin(pOff * 0.5)
                        val cr = cos(rOff * 0.5)
                        val sr = sin(rOff * 0.5)
                        val f = quatMul(r[0], r[1], r[2], r[3], cp * cr, sp * cr, -sp * sr, cp * sr)
                        qw = f[0]
                        qx = f[1]
                        qy = f[2]
                        qz = f[3]
                    }

                    // ext: reset flag for the driver
                    extBuffer.clear()
                    extBuffer.putTag("ext")
                    extBuffer.putBools(resetFrames > 0)
                    send(extBuffer)
                    if (resetFrames > 0) resetFrames--

                    posBuffer.clear()
                    posBuffer.putTag("pos")
                    posBuffer.putDoubles(tx, ty, tz)
                    send(posBuffer)

                    rotBuffer.clear()
                    rotBuffer.putTag("rot")
                    rotBuffer.putDoubles(qw, qx, qy, qz)
                    send(rotBuffer)

                    // values shared by the controller formats
                    val trig = st.trigger
                    val trigBtn = trig >= CLICK_AT
                    val trigCap = trigBtn || trig > CAP_AT
                    val anyFinger = st.middle > 0.0 || st.ring > 0.0 || st.pinky > 0.0
                    // Grip has an analog level for every format except Vive. The virtual grip
                    // control and analog Bluetooth bindings both update gripLevel (0..1).
                    // Keep finger bindings contributing to the aggregate grip value as well.
                    val gripLevel = ControllerLayouts.gripLevel.coerceIn(0.0, 1.0)
                    val fingerGrip = maxOf(st.middle, st.ring, st.pinky).coerceIn(0.0, 1.0)
                    val gripVal =
                        maxOf(gripLevel, fingerGrip, if (st.grip && gripLevel == 0.0) 1.0 else 0.0)
                    // The legacy packet boolean/cap bits remain digital. Vive only has this
                    // digital grip representation; the other formats also carry gripVal below.
                    val gripOn = st.grip || anyFinger || gripVal >= 0.5
                    val joyX = st.joyX
                    val joyY = st.joyY
                    val joyBtn = st.joyBtn
                    val joyCap = joyBtn || abs(joyX) > 0.1 || abs(joyY) > 0.1
                    val a = st.a
                    val b = st.b
                    val system = st.system
                    val select = st.select

                    when (packetFormat) {
                        "touch" -> {
                            touchBuffer.clear()
                            touchBuffer.putTag("itc")
                            touchBuffer.putBools(system, a, a, b, b, trigCap, joyBtn, joyCap)
                            touchBuffer.putDoubles(trig, gripVal, joyX, joyY)
                            send(touchBuffer)
                        }
                        "vive" -> {
                            val joyActive = joyX != 0.0 || joyY != 0.0
                            val padX = if (joyActive) joyX else st.touchX
                            val padY = if (joyActive) joyY else st.touchY
                            val padBtn = joyBtn || st.touchForce > 0.0
                            val padCap = padBtn || padX != 0.0 || padY != 0.0
                            viveBuffer.clear()
                            viveBuffer.putTag("ive")
                            viveBuffer.putBools(system, gripOn, select, trigBtn, padBtn, padCap)
                            viveBuffer.putDoubles(trig, padX, padY)
                            send(viveBuffer)
                        }
                        "frame" -> {
                            val yUp = st.yUp
                            val aDown = st.aDown
                            val xLeft = st.xLeft
                            val bRight = st.bRight
                            val bumper = st.bumper
                            frameBuffer.clear()
                            frameBuffer.putTag("ifm")
                            frameBuffer.putBools(
                                yUp,
                                yUp,
                                aDown,
                                aDown,
                                xLeft,
                                xLeft,
                                bRight,
                                bRight,
                                select,
                                select,
                                bumper,
                                bumper,
                                system,
                                system,
                                trigBtn,
                                trigCap,
                                gripOn,
                                gripOn,
                                joyBtn,
                                joyCap)
                            frameBuffer.putDoubles(trig, gripVal, joyX, joyY)
                            send(frameBuffer)
                        }
                        else -> { // index
                            val touchCap =
                                st.touchX != 0.0 || st.touchY != 0.0 || st.touchForce > CAP_AT
                            indexBuffer.clear()
                            indexBuffer.putTag("idx")
                            indexBuffer.putBools(
                                a,
                                b,
                                system,
                                joyBtn,
                                trigBtn,
                                a,
                                b,
                                system,
                                joyCap,
                                trigCap,
                                touchCap,
                                gripOn)
                            indexBuffer.putDoubles(
                                joyX,
                                joyY,
                                st.touchX,
                                st.touchY,
                                trig,
                                st.touchForce,
                                gripVal,
                                gripVal)
                            send(indexBuffer)
                        }
                    }

                    // skeletal fingers
                    skeletalBuffer.clear()
                    skeletalBuffer.putTag("skl")
                    val handActive =
                        st.joyX != 0.0 ||
                            st.joyY != 0.0 ||
                            st.joyBtn ||
                            st.touchX != 0.0 ||
                            st.touchY != 0.0 ||
                            st.touchForce != 0.0
                    st.flexions[0] = if (handActive) 1.0 else 0.0
                    st.flexions[4] = if (st.trigger > 0.1) 1.0 else 0.0
                    if (st.grip) {
                        st.flexions[8] = 1.0
                        st.flexions[12] = 1.0
                        st.flexions[16] = 1.0
                    } else {
                        st.flexions[8] = if (st.middle > 0.0) 1.0 else 0.0
                        st.flexions[12] = if (st.ring > 0.0) 1.0 else 0.0
                        st.flexions[16] = if (st.pinky > 0.0) 1.0 else 0.0
                    }
                    for (f in st.flexions) skeletalBuffer.putDouble(f)
                    for (sp in st.splays) skeletalBuffer.putDouble(sp)
                    send(skeletalBuffer)

                    Thread.sleep(1)
                } catch (e: IOException) {
                    Thread.sleep(200) // network down for a moment, keep trying
                }
            }
        } catch (e: InterruptedException) {
            // stopping
        } catch (e: Exception) {
            // bad ip or no socket, the sender just ends
        } finally {
            socket?.close()
        }
    }
}

fun quatMul(
    qw: Double,
    qx: Double,
    qy: Double,
    qz: Double,
    pw: Double,
    px: Double,
    py: Double,
    pz: Double
): DoubleArray =
    doubleArrayOf(
        qw * pw - qx * px - qy * py - qz * pz,
        qw * px + qx * pw + qy * pz - qz * py,
        qw * py - qx * pz + qy * pw + qz * px,
        qw * pz + qx * py - qy * px + qz * pw)

private fun ByteBuffer.putTag(tag: String): ByteBuffer = put(tag.toByteArray(Charsets.US_ASCII))

private fun ByteBuffer.putBools(vararg values: Boolean): ByteBuffer {
    for (v in values) put(if (v) 1.toByte() else 0.toByte())
    return this
}

private fun ByteBuffer.putDoubles(vararg values: Double): ByteBuffer {
    for (v in values) putDouble(v)
    return this
}
