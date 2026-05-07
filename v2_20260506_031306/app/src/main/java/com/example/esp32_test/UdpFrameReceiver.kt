package com.example.esp32_test

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Network
import android.os.Handler
import android.os.HandlerThread
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
class UdpFrameReceiver(
    private val network: Network?,
    private val esp32Ip: String = "192.168.4.1",
    private val helloPort: Int = 6789,
    private val framePort: Int = 6790,
) {

    @Volatile var isRunning = false

    private val latestFrame = AtomicReference<Bitmap?>(null)
    private val renderPending = AtomicBoolean(false)

    private var receiveThread: Thread? = null
    private var helloThread: Thread? = null
    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    private var socket: DatagramSocket? = null

    fun start(onFrame: (Bitmap) -> Unit, onError: (Exception) -> Unit) {
        isRunning = true

        renderThread = HandlerThread("udp-render").also {
            it.start()
            renderHandler = Handler(it.looper)
        }

        // Periodic HELLO to ESP32 → triggers / refreshes the stream
        helloThread = Thread {
            try {
                val helloSocket = DatagramSocket()
                network?.bindSocket(helloSocket)
                val target = InetSocketAddress(InetAddress.getByName(esp32Ip), helloPort)
                val payload = "HI".toByteArray()
                while (isRunning) {
                    try {
                        helloSocket.send(DatagramPacket(payload, payload.size, target))
                    } catch (_: Exception) { }
                    Thread.sleep(2000)
                }
                helloSocket.close()
            } catch (e: Exception) {
                if (isRunning) onError(e)
            }
        }.also {
            it.isDaemon = true
            it.name = "udp-hello"
            it.start()
        }

        receiveThread = Thread {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 256 * 1024 // bigger socket buffer → fewer drops
                    bind(InetSocketAddress(framePort))
                    soTimeout = 5000
                }
                network?.bindSocket(sock)
                socket = sock

                val buf = ByteArray(1500)
                val packet = DatagramPacket(buf, buf.size)
                val CHUNK_SIZE = 1400

                // Reusable frame assembly buffer — chunks written directly by offset.
                // No per-chunk allocation, no per-frame allocation → no GC pauses.
                val frameBuffer = ByteArray(96 * 1024)
                val chunkReceived = BooleanArray(256)
                var lastChunkLen = 0

                var currentFrameId = -1
                var totalChunks = 0
                var receivedChunks = 0
                var consecutiveTimeouts = 0

                while (isRunning) {
                    try {
                        sock.receive(packet)
                        consecutiveTimeouts = 0
                    } catch (e: java.net.SocketTimeoutException) {
                        consecutiveTimeouts++
                        if (consecutiveTimeouts >= 3 && isRunning) {
                            onError(Exception("UDP receive timeout"))
                            break
                        }
                        continue
                    }

                    if (packet.length < 8) continue
                    if (buf[0].toInt() and 0xFF != 0xAB) continue

                    val frameId = buf[1].toInt() and 0xFF
                    val chunkIdx = buf[2].toInt() and 0xFF
                    val total = buf[3].toInt() and 0xFF
                    val len = (buf[4].toInt() and 0xFF) or ((buf[5].toInt() and 0xFF) shl 8)

                    if (total == 0 || len <= 0 || 8 + len > packet.length) continue
                    val offset = chunkIdx * CHUNK_SIZE
                    if (offset + len > frameBuffer.size) continue

                    if (frameId != currentFrameId) {
                        // New frame -> reset state for the previous (drop incomplete)
                        for (i in 0 until totalChunks) chunkReceived[i] = false
                        currentFrameId = frameId
                        totalChunks = total
                        receivedChunks = 0
                        lastChunkLen = 0
                    }

                    if (chunkIdx >= totalChunks) continue
                    if (!chunkReceived[chunkIdx]) {
                        System.arraycopy(buf, 8, frameBuffer, offset, len)
                        chunkReceived[chunkIdx] = true
                        receivedChunks++
                        if (chunkIdx == totalChunks - 1) lastChunkLen = len
                    }

                    if (receivedChunks == totalChunks && lastChunkLen > 0) {
                        val totalSize = (totalChunks - 1) * CHUNK_SIZE + lastChunkLen
                        for (i in 0 until totalChunks) chunkReceived[i] = false
                        receivedChunks = 0
                        currentFrameId = -1
                        lastChunkLen = 0

                        val bmp = BitmapFactory.decodeByteArray(frameBuffer, 0, totalSize)
                        if (bmp != null) {
                            val old = latestFrame.getAndSet(bmp)
                            old?.recycle()
                            if (renderPending.compareAndSet(false, true)) {
                                renderHandler?.post {
                                    renderPending.set(false)
                                    val frame = latestFrame.getAndSet(null) ?: return@post
                                    onFrame(frame)
                                }
                            }
                        }
                    }
                }
                sock.close()
            } catch (e: Exception) {
                if (isRunning) onError(e)
            }
        }.also {
            it.isDaemon = true
            it.name = "udp-recv"
            it.start()
        }
    }

    fun stop() {
        isRunning = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        renderThread?.quitSafely()
        renderThread = null
        renderHandler = null
        latestFrame.getAndSet(null)?.recycle()
        renderPending.set(false)
        receiveThread = null
        helloThread = null
    }
}
