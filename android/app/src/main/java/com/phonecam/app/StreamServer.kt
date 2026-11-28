package com.phonecam.app

import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * TCP server on the phone's localhost. The PC reaches it through the USB cable
 * with `adb forward tcp:4747 tcp:4747`.
 *
 * Phone -> PC:  "PCAM" + u8 version(2), then messages:
 *     u8 1 (frame): i32 jpegLength, u16 rotationDegrees, u16 flags(bit0 = front camera), jpeg
 *     u8 2 (state): i32 length, UTF-8 JSON {caps, settings, lenses, lens, resolutions, resolution}
 *     u8 3 (status, every second): i32 length, UTF-8 JSON {seen, encoded, errors, lastError, problem}
 * PC -> phone:  one JSON command per line, e.g. {"set":{"iso":400}}, {"lens":1}, {"tap":[0.5,0.5]}
 *                and {"a":1} after the PC has finished each frame (flow control).
 *
 * Low lag: at most MAX_IN_FLIGHT frames are on the way at once, and when the PC is ready
 * the newest frame is sent (older ones are dropped), so delay can never pile up.
 */
class StreamServer(private val port: Int) {
    companion object { const val MAX_IN_FLIGHT = 2 }

    class Frame(val jpeg: ByteArray, val rotation: Int, val front: Boolean)

    private val latest = AtomicReference<Frame?>(null)
    private val pendingState = AtomicReference<ByteArray?>(null)
    private val pendingStatus = AtomicReference<ByteArray?>(null)
    private val lock = Object()
    @Volatile private var permits = Semaphore(MAX_IN_FLIGHT)
    @Volatile private var running = false
    @Volatile var clientConnected = false
        private set
    @Volatile var sentFrames = 0L
        private set
    private var serverSocket: ServerSocket? = null
    private var client: Socket? = null

    var onClientChanged: ((Boolean) -> Unit)? = null
    var onCommand: ((JSONObject) -> Unit)? = null

    fun start() {
        if (running) return
        running = true
        thread(name = "PhoneCamServer", isDaemon = true) {
            try {
                ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).use { ss ->
                    serverSocket = ss
                    while (running) {
                        val s = try { ss.accept() } catch (e: IOException) { break }
                        serve(s)
                    }
                }
            } catch (_: IOException) {
            }
        }
    }

    /** True when the PC still has MAX_IN_FLIGHT frames to process: skip encoding (saves battery/heat). */
    val busy: Boolean get() = permits.availablePermits() == 0

    private fun serve(s: Socket) {
        client = s
        latest.set(null)
        permits = Semaphore(MAX_IN_FLIGHT)
        val myPermits = permits
        clientConnected = true
        onClientChanged?.invoke(true)
        thread(name = "PhoneCamCommands", isDaemon = true) {
            try {
                s.getInputStream().bufferedReader().forEachLine { line ->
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
            s.tcpNoDelay = true
            s.sendBufferSize = 256 * 1024   // small buffer = no hidden queue of old frames
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))
            out.write("PCAM".toByteArray())
            out.writeByte(2)
            out.flush()
            while (running && !s.isClosed) {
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
            client = null
            clientConnected = false
            onClientChanged?.invoke(false)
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
        synchronized(lock) { lock.notifyAll() }
    }
}
