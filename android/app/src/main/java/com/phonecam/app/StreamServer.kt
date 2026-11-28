package com.phonecam.app

import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Tiny TCP server on the phone's localhost. The PC reaches it through the USB
 * cable with `adb forward tcp:4747 tcp:4747`.
 *
 * Wire format (phone -> PC):
 *   "PCAM" + u8 version(1)
 *   per frame: i32 jpegLength, u16 rotationDegrees, u16 flags(bit0 = front camera), jpeg bytes
 * Only the newest frame is ever sent, so latency stays low when the link is slow.
 */
class StreamServer(private val port: Int) {
    class Frame(val jpeg: ByteArray, val rotation: Int, val front: Boolean)

    private val latest = AtomicReference<Frame?>(null)
    private val lock = Object()
    @Volatile private var running = false
    @Volatile var clientConnected = false
        private set
    @Volatile var sentFrames = 0L
        private set
    private var serverSocket: ServerSocket? = null
    private var client: Socket? = null

    var onClientChanged: ((Boolean) -> Unit)? = null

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

    private fun serve(s: Socket) {
        client = s
        clientConnected = true
        onClientChanged?.invoke(true)
        try {
            s.tcpNoDelay = true
            s.sendBufferSize = 1 shl 20
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))
            out.write("PCAM".toByteArray())
            out.writeByte(1)
            out.flush()
            latest.set(null)
            while (running) {
                val f = nextFrame() ?: continue
                out.writeInt(f.jpeg.size)
                out.writeShort(f.rotation)
                out.writeShort(if (f.front) 1 else 0)
                out.write(f.jpeg)
                out.flush()
                sentFrames++
            }
        } catch (_: IOException) {
        } finally {
            try { s.close() } catch (_: IOException) {}
            client = null
            clientConnected = false
            onClientChanged?.invoke(false)
        }
    }

    private fun nextFrame(): Frame? {
        synchronized(lock) {
            latest.getAndSet(null)?.let { return it }
            lock.wait(500)
            return latest.getAndSet(null)
        }
    }

    fun publish(frame: Frame) {
        latest.set(frame)
        synchronized(lock) { lock.notifyAll() }
    }

    fun stop() {
        running = false
        try { client?.close() } catch (_: IOException) {}
        try { serverSocket?.close() } catch (_: IOException) {}
        synchronized(lock) { lock.notifyAll() }
    }
}
