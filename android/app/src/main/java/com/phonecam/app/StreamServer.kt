package com.phonecam.app

import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * TCP server the PC connects to.
 *
 *  - USB: the PC runs `adb forward tcp:4747 tcp:4747`, so it arrives from 127.0.0.1. No code needed.
 *  - Wi-Fi (when enabled): the PC finds the phone with a UDP broadcast "PHONECAM?" on port 4748,
 *    connects to <phone-ip>:4747 and must first send {"pair":"<6-digit code>"} - wrong code = refused.
 *
 * Phone -> PC:  "PCAM" + u8 version(2)   (or "PCAM" + 0xEE = wrong pairing code, then close)
 *     u8 1 (frame): i32 jpegLength, u16 rotationDegrees, u16 flags(bit0 = front camera), jpeg
 *     u8 2 (state): i32 length, UTF-8 JSON {caps, settings, lenses, lens, resolutions, resolution, link}
 *     u8 3 (status, every second): i32 length, UTF-8 JSON {seen, encoded, errors, lastError, problem}
 * PC -> phone:  one JSON command per line, e.g. {"set":{"iso":400}}, {"lens":1}, {"tap":[0.5,0.5]}
 *                and {"a":1} after the PC has finished each frame (flow control).
 *
 * Low lag: at most MAX_IN_FLIGHT frames are on the way at once, and when the PC is ready
 * the newest frame is sent (older ones are dropped), so delay can never pile up.
 * A new PC connection replaces the old one (e.g. switching from Wi-Fi to the cable).
 */
class StreamServer(private val port: Int) {
    companion object {
        const val MAX_IN_FLIGHT = 2
        const val DISCOVERY_PORT = 4748
        const val WRONG_CODE = 0xEE
    }

    class Frame(val jpeg: ByteArray, val rotation: Int, val front: Boolean)

    private val latest = AtomicReference<Frame?>(null)
    private val pendingState = AtomicReference<ByteArray?>(null)
    private val pendingStatus = AtomicReference<ByteArray?>(null)
    private val lock = Object()
    @Volatile private var permits = Semaphore(MAX_IN_FLIGHT)
    @Volatile private var running = false
    @Volatile var clientConnected = false
        private set
    /** True when the current PC is connected over Wi-Fi (false = USB cable). */
    @Volatile var clientIsWifi = false
        private set
    @Volatile var sentFrames = 0L
        private set
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var discovery: DatagramSocket? = null
    @Volatile private var client: Socket? = null

    @Volatile var wifiEnabled = false
        private set
    @Volatile var pairCode = "000000"
    var deviceName = "Android phone"

    var onClientChanged: ((Boolean) -> Unit)? = null
    var onCommand: ((JSONObject) -> Unit)? = null
    var onWrongCode: (() -> Unit)? = null

    fun start() {
        if (running) return
        running = true
        startListener()
    }

    /** Turn Wi-Fi connections on/off (re-opens the listening socket on all networks or only USB). */
    fun setWifi(enabled: Boolean) {
        if (enabled == wifiEnabled && serverSocket != null) return
        wifiEnabled = enabled
        if (!running) return
        try { serverSocket?.close() } catch (_: IOException) {}
        try { discovery?.close() } catch (_: IOException) {}
        startListener()
    }

    private fun startListener() {
        val wifi = wifiEnabled
        thread(name = "PhoneCamServer", isDaemon = true) {
            // The old socket may take a moment to release the port after a switch.
            var ss: ServerSocket? = null
            for (attempt in 0 until 20) {
                try {
                    ss = ServerSocket().apply {
                        reuseAddress = true
                        bind(if (wifi) InetSocketAddress(port) else InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4)
                    }
                    break
                } catch (_: IOException) {
                    Thread.sleep(250)
                }
            }
            if (ss == null) return@thread
            serverSocket = ss
            if (wifi) startDiscovery()
            ss.use {
                while (running && serverSocket === ss) {
                    val s = try { ss.accept() } catch (e: IOException) { break }
                    thread(name = "PhoneCamClient", isDaemon = true) { serve(s) }
                }
            }
        }
    }

    /** Answers "PHONECAM?" broadcasts so the PC can find this phone without typing an address. */
    private fun startDiscovery() {
        thread(name = "PhoneCamDiscovery", isDaemon = true) {
            try {
                DatagramSocket(null).use { ds ->
                    ds.reuseAddress = true
                    ds.broadcast = true
                    ds.bind(InetSocketAddress(DISCOVERY_PORT))
                    discovery = ds
                    val buf = ByteArray(256)
                    while (running && wifiEnabled && discovery === ds) {
                        val p = DatagramPacket(buf, buf.size)
                        ds.receive(p)
                        if (String(p.data, 0, p.length).startsWith("PHONECAM?")) {
                            val reply = JSONObject().put("phonecam", 1).put("name", deviceName)
                                .put("port", port).toString().toByteArray()
                            ds.send(DatagramPacket(reply, reply.size, p.address, p.port))
                        }
                    }
                }
            } catch (_: IOException) {
            }
        }
    }

    /** True when the PC still has MAX_IN_FLIGHT frames to process: skip encoding (saves battery/heat). */
    val busy: Boolean get() = permits.availablePermits() == 0

    private fun serve(s: Socket) {
        val viaWifi = !s.inetAddress.isLoopbackAddress
        val reader: BufferedReader
        val out: DataOutputStream
        try {
            s.tcpNoDelay = true
            s.sendBufferSize = 256 * 1024   // small buffer = no hidden queue of old frames
            reader = s.getInputStream().bufferedReader()
            out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))
            if (viaWifi) {
                // Wi-Fi: the PC must prove it knows the code shown on this phone.
                s.soTimeout = 5000
                val code = try { JSONObject(reader.readLine() ?: "").optString("pair") } catch (_: Exception) { "" }
                s.soTimeout = 0
                if (!wifiEnabled || code != pairCode) {
                    out.write("PCAM".toByteArray()); out.writeByte(WRONG_CODE); out.flush()
                    s.close()
                    if (wifiEnabled) onWrongCode?.invoke()
                    return
                }
            }
        } catch (_: IOException) {
            try { s.close() } catch (_: IOException) {}
            return
        }

        // This PC wins: drop any previous connection (e.g. Wi-Fi -> cable).
        val old = client
        client = s
        try { old?.close() } catch (_: IOException) {}
        latest.set(null)
        permits = Semaphore(MAX_IN_FLIGHT)
        val myPermits = permits
        clientIsWifi = viaWifi
        clientConnected = true
        onClientChanged?.invoke(true)

        thread(name = "PhoneCamCommands", isDaemon = true) {
            try {
                reader.forEachLine { line ->
                    if (line == "{\"a\":1}") {
                        if (myPermits.availablePermits() < MAX_IN_FLIGHT) myPermits.release()
                    } else if (line.isNotBlank()) {
                        try { onCommand?.invoke(JSONObject(line)) } catch (_: Exception) {}
                    }
                }
            } catch (_: IOException) {
            }
        }
        try {
            out.write("PCAM".toByteArray())
            out.writeByte(2)
            out.flush()
            while (running && !s.isClosed && client === s) {
                val state: ByteArray?
                val status: ByteArray?
                synchronized(lock) {
                    if (latest.get() == null && pendingState.get() == null && pendingStatus.get() == null) lock.wait(500)
                    state = pendingState.getAndSet(null)
                    status = pendingStatus.getAndSet(null)
                }
                var frame: Frame? = null
                if (latest.get() != null && myPermits.tryAcquire(200, TimeUnit.MILLISECONDS)) {
                    frame = latest.getAndSet(null)          // newest frame at the moment the PC is ready
                    if (frame == null) myPermits.release()
                }
                if (state != null) {
                    out.writeByte(2)
                    out.writeInt(state.size)
                    out.write(state)
                }
                if (status != null) {
                    out.writeByte(3)
                    out.writeInt(status.size)
                    out.write(status)
                }
                if (frame != null) {
                    out.writeByte(1)
                    out.writeInt(frame.jpeg.size)
                    out.writeShort(frame.rotation)
                    out.writeShort(if (frame.front) 1 else 0)
                    out.write(frame.jpeg)
                    sentFrames++
                }
                if (state != null || status != null || frame != null) out.flush()
            }
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
        } finally {
            try { s.close() } catch (_: IOException) {}
            if (client === s) {
                client = null
                clientConnected = false
                onClientChanged?.invoke(false)
            }
        }
    }

    fun publish(frame: Frame) {
        latest.set(frame)
        synchronized(lock) { lock.notifyAll() }
    }

    fun sendState(json: JSONObject) {
        pendingState.set(json.toString().toByteArray())
        synchronized(lock) { lock.notifyAll() }
    }

    /** Small heartbeat so the PC knows the link is alive even when no frames come. */
    fun sendStatus(json: JSONObject) {
        pendingStatus.set(json.toString().toByteArray())
        synchronized(lock) { lock.notifyAll() }
    }

    fun stop() {
        running = false
        try { client?.close() } catch (_: IOException) {}
        try { serverSocket?.close() } catch (_: IOException) {}
        try { discovery?.close() } catch (_: IOException) {}
        synchronized(lock) { lock.notifyAll() }
    }
}
