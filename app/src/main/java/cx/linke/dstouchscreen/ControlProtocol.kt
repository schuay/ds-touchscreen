// Copyright 2026 The ds-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.dstouchscreen

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import org.json.JSONException
import org.json.JSONObject

enum class EmulationState {
    IDLE,
    RUNNING,
    PAUSED;

    companion object {
        fun fromWire(value: String): EmulationState? =
            when (value) {
                "idle" -> IDLE
                "running" -> RUNNING
                "paused" -> PAUSED
                else -> null
            }
    }
}

sealed interface ServerControlMessage {
    data class State(
        val capabilities: Set<String>,
        val state: EmulationState,
        val title: String,
        val libraryRev: Long,
        val gameId: Int,
        val newestSaveEpochSec: Long,
        val video: Boolean,
    ) : ServerControlMessage

    data class LibraryChunk(
        val rev: Long,
        val index: Int,
        val count: Int,
        val games: List<RawLibraryGame>,
    ) : ServerControlMessage

    data class Result(val id: Long, val ok: Boolean, val message: String) : ServerControlMessage
}

data class RawLibraryGame(
    val id: Int,
    val title: String,
    val favorite: Boolean,
    val playTimeSec: Long,
    val iconPngBytes: ByteArray?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RawLibraryGame) return false
        return id == other.id &&
            title == other.title &&
            favorite == other.favorite &&
            playTimeSec == other.playTimeSec &&
            (iconPngBytes contentEquals other.iconPngBytes)
    }

    override fun hashCode(): Int {
        var result = id
        result = 31 * result + title.hashCode()
        result = 31 * result + favorite.hashCode()
        result = 31 * result + playTimeSec.hashCode()
        result = 31 * result + (iconPngBytes?.contentHashCode() ?: 0)
        return result
    }
}

sealed interface ClientCommand {
    val id: Long

    data class Boot(override val id: Long, val rev: Long, val game: Int) : ClientCommand

    data class SetPaused(override val id: Long, val paused: Boolean) : ClientCommand

    data class SaveState(override val id: Long) : ClientCommand

    data class LoadState(override val id: Long) : ClientCommand

    data class Stop(override val id: Long) : ClientCommand

    data class Quit(override val id: Long) : ClientCommand
}

object ControlProtocol {
    const val CAP_LIBRARY = "library"
    const val CAP_PAUSE = "pause"
    const val CAP_SAVESTATES = "savestates"
    const val CAP_STOP = "stop"
    const val CAP_QUIT = "quit"

    private const val MAX_LIBRARY_CHUNKS = 4_096

    fun isControlFrame(rawFlags: Int): Boolean = rawFlags == Protocol.FLAG_CONTROL

    fun hasUnknownVideoFlags(rawFlags: Int): Boolean =
        (rawFlags and Protocol.FLAG_VIDEO_MASK.inv()) != 0

    fun parseServerMessage(payload: ByteArray, length: Int = payload.size): ServerControlMessage? {
        if (length <= 0 || length > payload.size) return null
        val text = String(payload, 0, length, StandardCharsets.UTF_8)
        return parseServerMessage(text)
    }

    fun parseServerMessage(jsonText: String): ServerControlMessage? {
        val obj =
            try {
                JSONObject(jsonText)
            } catch (_: JSONException) {
                return null
            }

        return when (obj.optNonNullString("type", "")) {
            "state" -> parseState(obj)
            "library" -> parseLibraryChunk(obj)
            "result" -> parseResult(obj)
            else -> null
        }
    }

    private fun parseState(obj: JSONObject): ServerControlMessage.State? {
        val state = EmulationState.fromWire(obj.optNonNullString("state", "")) ?: return null
        val caps = LinkedHashSet<String>()
        val capsArr = obj.optJSONArray("capabilities")
        if (capsArr != null) {
            for (i in 0 until capsArr.length()) {
                if (!capsArr.isNull(i)) {
                    val cap = capsArr.optString(i, "")
                    if (cap.isNotEmpty()) {
                        caps.add(cap)
                    }
                }
            }
        }
        return ServerControlMessage.State(
            capabilities = caps,
            state = state,
            title = obj.optNonNullString("title", ""),
            libraryRev = obj.optLong("libraryRev", 0L),
            gameId = obj.optInt("gameId", -1),
            newestSaveEpochSec = obj.optLong("newestSaveEpochSec", 0L).coerceAtLeast(0L),
            video = obj.optBoolean("video", true),
        )
    }

    private fun parseLibraryChunk(obj: JSONObject): ServerControlMessage.LibraryChunk? {
        if (!obj.has("rev") || !obj.has("index") || !obj.has("count") || !obj.has("games")) {
            return null
        }
        return try {
            val rev = obj.getLong("rev")
            val index = obj.getInt("index")
            val count = obj.getInt("count")
            if (rev < 0L || count !in 1..MAX_LIBRARY_CHUNKS || index !in 0 until count) {
                return null
            }
            val gamesArr = obj.getJSONArray("games")
            val games = ArrayList<RawLibraryGame>(gamesArr.length())
            val decoder = Base64.getDecoder()
            for (i in 0 until gamesArr.length()) {
                val g = gamesArr.getJSONObject(i)
                val id = g.getInt("id")
                if (id < 0) {
                    return null
                }
                val title = g.optNonNullString("title", "")
                val favorite = g.optBoolean("favorite", false)
                val playTimeSec = g.optLong("playTimeSec", 0L).coerceAtLeast(0L)
                val iconBytes =
                    if (g.has("iconPngB64") && !g.isNull("iconPngB64")) {
                        val b64 = g.optNonNullString("iconPngB64", "")
                        if (b64.isNotEmpty()) {
                            runCatching { decoder.decode(b64) }.getOrNull()
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                games.add(
                    RawLibraryGame(
                        id = id,
                        title = title,
                        favorite = favorite,
                        playTimeSec = playTimeSec,
                        iconPngBytes = iconBytes,
                    )
                )
            }
            ServerControlMessage.LibraryChunk(
                rev = rev,
                index = index,
                count = count,
                games = games,
            )
        } catch (_: JSONException) {
            null
        }
    }

    private fun parseResult(obj: JSONObject): ServerControlMessage.Result? {
        if (!obj.has("id") || !obj.has("ok")) return null
        return try {
            ServerControlMessage.Result(
                id = obj.getLong("id"),
                ok = obj.getBoolean("ok"),
                message = obj.optNonNullString("message", ""),
            )
        } catch (_: JSONException) {
            null
        }
    }

    private fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
        if (isNull(key)) fallback else optString(key, fallback)

    fun requiredCapability(command: ClientCommand): String =
        when (command) {
            is ClientCommand.Boot -> CAP_LIBRARY
            is ClientCommand.SetPaused -> CAP_PAUSE
            is ClientCommand.SaveState,
            is ClientCommand.LoadState -> CAP_SAVESTATES
            is ClientCommand.Stop -> CAP_STOP
            is ClientCommand.Quit -> CAP_QUIT
        }

    fun encodeCommandJson(command: ClientCommand): String {
        val obj = JSONObject()
        obj.put("id", command.id)
        when (command) {
            is ClientCommand.Boot -> {
                obj.put("cmd", "boot")
                obj.put("rev", command.rev)
                obj.put("game", command.game)
            }
            is ClientCommand.SetPaused -> {
                obj.put("cmd", "set_paused")
                obj.put("paused", command.paused)
            }
            is ClientCommand.SaveState -> {
                obj.put("cmd", "save_state")
            }
            is ClientCommand.LoadState -> {
                obj.put("cmd", "load_state")
            }
            is ClientCommand.Stop -> {
                obj.put("cmd", "stop")
            }
            is ClientCommand.Quit -> {
                obj.put("cmd", "quit")
            }
        }
        return obj.toString()
    }

    fun encodeCommandPacket(command: ClientCommand): ByteArray? {
        val jsonBytes = encodeCommandJson(command).toByteArray(StandardCharsets.UTF_8)
        if (jsonBytes.isEmpty() || jsonBytes.size > Protocol.MAX_CONTROL_BYTES) {
            return null
        }
        val packet = ByteArray(1 + 4 + jsonBytes.size)
        val buffer = ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN)
        buffer.put(Protocol.ACTION_CONTROL.toByte())
        buffer.putInt(jsonBytes.size)
        buffer.put(jsonBytes)
        return packet
    }

    fun formatPlayTime(playTimeSec: Long): String {
        if (playTimeSec <= 0L) return "New"
        if (playTimeSec < 60L) return "<1m"
        val totalMinutes = playTimeSec / 60L
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours <= 0L -> "${minutes}m"
            minutes == 0L -> "${hours}h"
            else -> "${hours}h ${minutes}m"
        }
    }

    fun formatSaveAge(newestSaveEpochSec: Long, nowEpochSec: Long): String? {
        if (newestSaveEpochSec <= 0L) return null
        val ageSec = nowEpochSec - newestSaveEpochSec
        return when {
            ageSec < 60L -> "Just now"
            ageSec < 3_600L -> "${ageSec / 60L}m ago"
            ageSec < 86_400L -> "${ageSec / 3_600L}h ago"
            else -> "${ageSec / 86_400L}d ago"
        }
    }

    fun computePixelArtIconSizePx(targetPx: Int, baseSizePx: Int = 48): Int {
        val safeBase = baseSizePx.coerceAtLeast(1)
        return maxOf(1, targetPx / safeBase) * safeBase
    }

    fun computeLibraryColumns(widthDp: Int): Int = maxOf(3, widthDp / 168)
}

class LibraryChunkAssembler<T> {
    private var activeRev: Long? = null
    private var expectedCount: Int = 0
    private var chunks: Array<List<T>?> = emptyArray()
    private var receivedCount: Int = 0

    fun reset() {
        activeRev = null
        expectedCount = 0
        chunks = emptyArray()
        receivedCount = 0
    }

    fun onChunk(rev: Long, index: Int, count: Int, items: List<T>): Pair<Long, List<T>>? {
        if (count <= 0 || index !in 0 until count) return null

        if (activeRev != rev || expectedCount != count) {
            activeRev = rev
            expectedCount = count
            chunks = arrayOfNulls(count)
            receivedCount = 0
        }

        if (chunks[index] == null) {
            receivedCount++
        }
        chunks[index] = items

        if (receivedCount < expectedCount) {
            return null
        }

        val combined = ArrayList<T>()
        for (part in chunks) {
            if (part != null) {
                combined.addAll(part)
            }
        }
        reset()
        return rev to combined
    }
}
