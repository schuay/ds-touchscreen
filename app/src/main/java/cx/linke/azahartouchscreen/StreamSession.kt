// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

data class LibraryGame(
    val id: Int,
    val title: String,
    val favorite: Boolean,
    val playTimeSec: Long,
    val icon: Bitmap?,
)

data class LibrarySnapshot(val rev: Long, val games: List<LibraryGame>)

class StreamSession(
    val endpoint: HostEndpoint,
    private val surface: Surface,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected(session: StreamSession)

        fun onDisconnected(session: StreamSession, reason: String)

        fun onStateChanged(session: StreamSession, state: ServerControlMessage.State) {}

        fun onLibraryUpdated(session: StreamSession, snapshot: LibrarySnapshot) {}

        fun onCommandResult(session: StreamSession, result: ServerControlMessage.Result) {}
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val touchLock = Object()
    private val controlLock = Object()
    private val touchCoalescer = TouchCoalescer()
    private val controlSendQueue = ArrayDeque<ByteArray>()
    private val controlReceiveQueue = ArrayDeque<ByteArray>()

    @Volatile private var running = true
    @Volatile private var streamReady = false

    private var socket: Socket? = null
    private var netThread: Thread? = null
    private var outputDrainThread: Thread? = null
    private var touchThread: Thread? = null
    private var controlThread: Thread? = null

    fun start() {
        synchronized(stateLock) {
            if (!running || netThread != null) return
            val thread = Thread(::runNetLoop, "azahar-net").apply { isDaemon = true }
            netThread = thread
            thread.start()
        }
    }

    fun sendTouch(action: Int, x: Float, y: Float) {
        if (!streamReady) return
        synchronized(touchLock) {
            if (!streamReady) return
            touchCoalescer.enqueue(TouchEvent(action, x, y))
            touchLock.notify()
        }
    }

    fun sendCommand(command: ClientCommand): Boolean {
        if (!streamReady) return false
        val packet = ControlProtocol.encodeCommandPacket(command) ?: return false
        synchronized(touchLock) {
            if (!streamReady || controlSendQueue.size >= MAX_CONTROL_OUT_QUEUE) return false
            controlSendQueue.addLast(packet)
            touchLock.notify()
            return true
        }
    }

    fun stop() {
        val socketToClose: Socket?
        val netToInterrupt: Thread?
        val touchToInterrupt: Thread?
        val controlToInterrupt: Thread?
        synchronized(stateLock) {
            running = false
            streamReady = false
            socketToClose = socket
            socket = null
            netToInterrupt = netThread
            touchToInterrupt = touchThread
            controlToInterrupt = controlThread
        }

        // Notify touchLock and controlLock strictly after running = false and never nested under
        // stateLock.
        synchronized(touchLock) {
            controlSendQueue.clear()
            touchCoalescer.clear()
            touchLock.notifyAll()
        }
        synchronized(controlLock) {
            controlReceiveQueue.clear()
            controlLock.notifyAll()
        }

        touchToInterrupt?.interrupt()
        controlToInterrupt?.interrupt()
        netToInterrupt?.interrupt()
        runCatching { socketToClose?.close() }
    }

    fun stopAndAwait(timeoutMs: Long = 500L) {
        stop()
        val thread = synchronized(stateLock) { netThread }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(timeoutMs) }
        }
    }

    private fun runNetLoop() {
        var codec: MediaCodec? = null
        var codecStarted = false
        var disconnectReason = "Disconnected"

        try {
            val connectedSocket = connectSocket { disconnectReason = it } ?: return
            val input =
                DataInputStream(BufferedInputStream(connectedSocket.getInputStream(), 65_536))
            val output = connectedSocket.getOutputStream()

            synchronized(stateLock) {
                if (!running || !surface.isValid) {
                    disconnectReason = "Surface unavailable"
                    return
                }
            }

            val setup = createAndConfigureDecoder(surface)
            codec = setup.codec
            codec.start()
            codecStarted = true
            val adaptivePlaybackConfigured = setup.adaptivePlaybackConfigured

            val drain =
                Thread({ runOutputDrainLoop(codec) }, "azahar-drain").apply { isDaemon = true }
            val touch = Thread({ runTouchLoop(output) }, "azahar-touch").apply { isDaemon = true }
            val control = Thread(::runControlLoop, "azahar-control").apply { isDaemon = true }
            synchronized(stateLock) {
                if (!running) return
                outputDrainThread = drain
                touchThread = touch
                controlThread = control
                streamReady = true
            }
            drain.start()
            touch.start()
            control.start()

            mainHandler.post {
                if (running) {
                    listener.onConnected(this)
                }
            }

            var scratch = ByteArray(65_536)
            var lastPtsUs = 0L
            var hasQueuedVideoFrame = false
            var controlTimeoutEnabled = false

            while (running) {
                val size = input.readInt()
                val rawFlags = input.readInt()
                if (size <= 0 || size > Protocol.MAX_FRAME_SIZE) {
                    disconnectReason = "Invalid frame size: $size"
                    break
                }
                if (scratch.size < size) {
                    scratch = ByteArray(size)
                }
                input.readFully(scratch, 0, size)

                if (ControlProtocol.isControlFrame(rawFlags)) {
                    if (size > MAX_CONTROL_FRAME_BYTES) {
                        disconnectReason = "Control frame too large: $size"
                        break
                    }
                    if (!controlTimeoutEnabled) {
                        connectedSocket.soTimeout = CONTROL_READ_TIMEOUT_MS
                        controlTimeoutEnabled = true
                    }
                    val payloadCopy = scratch.copyOf(size)
                    enqueueControlPayload(payloadCopy)
                    continue
                }

                if (ControlProtocol.hasUnknownVideoFlags(rawFlags)) {
                    continue
                }

                val flags =
                    rawFlags and
                        (MediaCodec.BUFFER_FLAG_KEY_FRAME or MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                val isCodecConfig = (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                if (isCodecConfig && hasQueuedVideoFrame && !adaptivePlaybackConfigured) {
                    disconnectReason = "Stream format changed"
                    break
                }

                var inIndex = -1
                while (running && inIndex < 0) {
                    inIndex = codec.dequeueInputBuffer(DEQUEUE_INPUT_TIMEOUT_US)
                }
                if (!running || inIndex < 0) break

                val inputBuffer = codec.getInputBuffer(inIndex)
                if (inputBuffer == null || size > inputBuffer.remaining()) {
                    codec.queueInputBuffer(inIndex, 0, 0, 0L, 0)
                    disconnectReason = "Frame exceeds decoder buffer ($size bytes)"
                    break
                }

                inputBuffer.put(scratch, 0, size)
                val ptsUs =
                    if (isCodecConfig) {
                        0L
                    } else {
                        val nowUs = System.nanoTime() / 1_000L
                        val pts = maxOf(nowUs, lastPtsUs + 1L)
                        lastPtsUs = pts
                        hasQueuedVideoFrame = true
                        pts
                    }
                codec.queueInputBuffer(inIndex, 0, size, ptsUs, flags)
            }
        } catch (_: EOFException) {
            disconnectReason = "Host closed connection"
        } catch (_: SocketTimeoutException) {
            disconnectReason = "Host timed out"
        } catch (e: IOException) {
            disconnectReason = e.message ?: "Connection lost"
        } catch (e: MediaCodec.CodecException) {
            Log.w(TAG, "MediaCodec error", e)
            disconnectReason = "Video decoder error"
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Decoder state error", e)
            disconnectReason = e.message ?: "Video decoder stopped"
        } finally {
            val socketToClose: Socket?
            val drain: Thread?
            val touch: Thread?
            val control: Thread?
            synchronized(stateLock) {
                running = false
                streamReady = false
                socketToClose = socket
                socket = null
                drain = outputDrainThread
                touch = touchThread
                control = controlThread
            }
            synchronized(touchLock) {
                controlSendQueue.clear()
                touchCoalescer.clear()
                touchLock.notifyAll()
            }
            synchronized(controlLock) {
                controlReceiveQueue.clear()
                controlLock.notifyAll()
            }
            touch?.interrupt()
            control?.interrupt()
            runCatching { socketToClose?.close() }

            if (drain != null && drain !== Thread.currentThread()) {
                runCatching { drain.join(TEARDOWN_JOIN_TIMEOUT_MS) }
            }
            if (touch != null && touch !== Thread.currentThread()) {
                runCatching { touch.join(TEARDOWN_JOIN_TIMEOUT_MS) }
            }
            if (control != null && control !== Thread.currentThread()) {
                runCatching { control.join(TEARDOWN_JOIN_TIMEOUT_MS) }
            }

            if (codec != null) {
                if (codecStarted) {
                    runCatching { codec.stop() }
                }
                runCatching { codec.release() }
            }

            val reason = disconnectReason
            mainHandler.post { listener.onDisconnected(this, reason) }
        }
    }

    private fun enqueueControlPayload(payload: ByteArray) {
        synchronized(controlLock) {
            while (running && controlReceiveQueue.size >= MAX_CONTROL_IN_QUEUE) {
                try {
                    controlLock.wait()
                } catch (_: InterruptedException) {
                    return
                }
            }
            if (!running) return
            controlReceiveQueue.addLast(payload)
            controlLock.notify()
        }
    }

    private fun runControlLoop() {
        val libraryAssembler = LibraryChunkAssembler<LibraryGame>()
        val bitmapOpts = BitmapFactory.Options().apply { inScaled = false }
        try {
            while (running) {
                val payload =
                    synchronized(controlLock) {
                        while (running && controlReceiveQueue.isEmpty()) {
                            controlLock.wait()
                        }
                        if (!running) {
                            null
                        } else {
                            val item = controlReceiveQueue.removeFirst()
                            controlLock.notify()
                            item
                        }
                    } ?: break

                when (val msg = ControlProtocol.parseServerMessage(payload)) {
                    is ServerControlMessage.State -> {
                        mainHandler.post {
                            if (running) {
                                listener.onStateChanged(this, msg)
                            }
                        }
                    }
                    is ServerControlMessage.Result -> {
                        mainHandler.post {
                            if (running) {
                                listener.onCommandResult(this, msg)
                            }
                        }
                    }
                    is ServerControlMessage.LibraryChunk -> {
                        val decodedGames =
                            ArrayList<LibraryGame>(msg.games.size).apply {
                                for (raw in msg.games) {
                                    val bmp =
                                        raw.iconPngBytes?.let { bytes ->
                                            runCatching {
                                                    BitmapFactory.decodeByteArray(
                                                        bytes,
                                                        0,
                                                        bytes.size,
                                                        bitmapOpts,
                                                    )
                                                }
                                                .getOrNull()
                                        }
                                    add(
                                        LibraryGame(
                                            id = raw.id,
                                            title = raw.title,
                                            favorite = raw.favorite,
                                            playTimeSec = raw.playTimeSec,
                                            icon = bmp,
                                        )
                                    )
                                }
                            }
                        val completed =
                            libraryAssembler.onChunk(msg.rev, msg.index, msg.count, decodedGames)
                        if (completed != null) {
                            val snapshot = LibrarySnapshot(completed.first, completed.second)
                            mainHandler.post {
                                if (running) {
                                    listener.onLibraryUpdated(this, snapshot)
                                }
                            }
                        }
                    }
                    null -> Unit
                }
            }
        } catch (_: InterruptedException) {
            // Expected during stop().
        }
    }

    private fun connectSocket(onError: (String) -> Unit): Socket? {
        for (attempt in 1..CONNECT_ATTEMPTS) {
            if (!running) return null

            val candidate = Socket()
            try {
                candidate.tcpNoDelay = true
                candidate.receiveBufferSize = SOCKET_RCVBUF_BYTES
                candidate.keepAlive = true
                candidate.soTimeout = 0

                synchronized(stateLock) {
                    if (!running) {
                        runCatching { candidate.close() }
                        return null
                    }
                    socket = candidate
                }

                candidate.connect(
                    InetSocketAddress(endpoint.host, endpoint.port),
                    CONNECT_TIMEOUT_MS,
                )
                return candidate
            } catch (e: Exception) {
                synchronized(stateLock) {
                    if (socket === candidate) {
                        socket = null
                    }
                }
                runCatching { candidate.close() }
                onError(e.message ?: "Unable to connect to ${endpoint.host}:${endpoint.port}")
                if (!running || attempt == CONNECT_ATTEMPTS) return null
                try {
                    Thread.sleep(CONNECT_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }
        return null
    }

    private data class DecoderSetup(val codec: MediaCodec, val adaptivePlaybackConfigured: Boolean)

    private fun createAndConfigureDecoder(targetSurface: Surface): DecoderSetup {
        val codec = createPreferredAvcDecoder()
        try {
            val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val supportsAdaptive =
                caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback)
            val supportsLowLatency =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)

            val attempts =
                listOf(
                    buildDecoderFormat(
                        supportsAdaptive = supportsAdaptive,
                        supportsLowLatency = supportsLowLatency,
                        includeAdaptive = true,
                        includeLowLatency = true,
                    ),
                    buildDecoderFormat(
                        supportsAdaptive = supportsAdaptive,
                        supportsLowLatency = false,
                        includeAdaptive = true,
                        includeLowLatency = false,
                    ),
                    buildDecoderFormat(
                        supportsAdaptive = false,
                        supportsLowLatency = false,
                        includeAdaptive = false,
                        includeLowLatency = false,
                    ),
                )

            var lastError: Exception? = null
            for ((idx, format) in attempts.withIndex()) {
                try {
                    codec.configure(format, targetSurface, null, 0)
                    return DecoderSetup(
                        codec = codec,
                        adaptivePlaybackConfigured = supportsAdaptive && idx < 2,
                    )
                } catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "Decoder configure step ${idx + 1} failed, retrying fallback", e)
                }
            }
            throw lastError ?: IllegalStateException("Failed to configure AVC decoder")
        } catch (e: Exception) {
            runCatching { codec.release() }
            throw e
        }
    }

    private fun createPreferredAvcDecoder(): MediaCodec {
        var lowLatencyHwName: String? = null
        var firstHwName: String? = null

        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            if (info.isEncoder || !info.isHardwareAccelerated) continue
            if (info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }) {
                continue
            }
            if (firstHwName == null) {
                firstHwName = info.name
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val caps =
                    runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }
                        .getOrNull()
                if (
                    caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) ==
                        true
                ) {
                    lowLatencyHwName = info.name
                    break
                }
            }
        }

        val chosen = lowLatencyHwName ?: firstHwName
        return if (chosen != null) {
            MediaCodec.createByCodecName(chosen)
        } else {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
    }

    private fun buildDecoderFormat(
        supportsAdaptive: Boolean,
        supportsLowLatency: Boolean,
        includeAdaptive: Boolean,
        includeLowLatency: Boolean,
    ): MediaFormat {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 640, 480)
        // Leave KEY_COLOR_FORMAT unset so HAL chooses its optimal opaque surface format.
        if (includeAdaptive) {
            if (supportsAdaptive) {
                format.setInteger(MediaFormat.KEY_MAX_WIDTH, 1280)
                format.setInteger(MediaFormat.KEY_MAX_HEIGHT, 960)
            }
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_DECODER_INPUT_BYTES)
        }
        if (includeLowLatency) {
            if (supportsLowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
        }
        return format
    }

    private fun runOutputDrainLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_OUTPUT_TIMEOUT_US)
                when {
                    outIndex >= 0 -> {
                        var latestIdx = outIndex
                        while (running) {
                            val nextIdx = codec.dequeueOutputBuffer(info, 0L)
                            when {
                                nextIdx >= 0 -> {
                                    codec.releaseOutputBuffer(latestIdx, false)
                                    latestIdx = nextIdx
                                }
                                nextIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    Log.d(TAG, "Output format changed: ${codec.outputFormat}")
                                }
                                @Suppress("DEPRECATION") nextIdx ==
                                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                                    Log.d(TAG, "Output buffers changed")
                                }
                                else -> break
                            }
                        }
                        codec.releaseOutputBuffer(latestIdx, running)
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.d(TAG, "Output format changed: ${codec.outputFormat}")
                    }
                    @Suppress("DEPRECATION") outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                        Log.d(TAG, "Output buffers changed")
                    }
                }
            }
        } catch (e: MediaCodec.CodecException) {
            if (running) {
                Log.w(TAG, "Output drain codec error", e)
                stop()
            }
        } catch (e: IllegalStateException) {
            if (running) {
                Log.w(TAG, "Output drain state error", e)
                stop()
            }
        }
    }

    private fun runTouchLoop(output: OutputStream) {
        val buf = TouchPacket.allocateBuffer()
        try {
            while (running) {
                var controlPacket: ByteArray? = null
                var touchEvent: TouchEvent? = null
                synchronized(touchLock) {
                    while (running && controlSendQueue.isEmpty() && touchCoalescer.isEmpty()) {
                        touchLock.wait()
                    }
                    if (!running) {
                        return
                    }
                    if (controlSendQueue.isNotEmpty()) {
                        controlPacket = controlSendQueue.removeFirst()
                    } else {
                        touchEvent = touchCoalescer.poll()
                    }
                }

                val packet = controlPacket
                if (packet != null) {
                    output.write(packet)
                    output.flush()
                } else {
                    val event = touchEvent ?: continue
                    TouchPacket.encode(event.action, event.x, event.y, buf)
                    output.write(buf.array(), 0, Protocol.TOUCH_PACKET_SIZE)
                }
            }
        } catch (_: InterruptedException) {
            // Expected during stop().
        } catch (e: IOException) {
            if (running) {
                Log.w(TAG, "Socket write failed", e)
                stop()
            }
        }
    }

    private companion object {
        const val TAG = "StreamSession"
        const val CONNECT_ATTEMPTS = 3
        const val CONNECT_TIMEOUT_MS = 1_500
        const val CONNECT_RETRY_DELAY_MS = 300L
        const val CONTROL_READ_TIMEOUT_MS = 15_000
        const val SOCKET_RCVBUF_BYTES = 262_144
        const val MAX_DECODER_INPUT_BYTES = 512 * 1024
        const val MAX_CONTROL_FRAME_BYTES = 512 * 1024
        const val MAX_CONTROL_OUT_QUEUE = 64
        const val MAX_CONTROL_IN_QUEUE = 32
        const val DEQUEUE_INPUT_TIMEOUT_US = 50_000L
        const val DEQUEUE_OUTPUT_TIMEOUT_US = 20_000L
        const val TEARDOWN_JOIN_TIMEOUT_MS = 500L
    }
}
