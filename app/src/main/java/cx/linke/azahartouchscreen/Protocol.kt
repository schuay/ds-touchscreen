// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Protocol {
    const val SERVICE_TYPE = "_azahar._tcp."
    const val SERVICE_NAME_PREFIX = "Azahar-"
    const val DEFAULT_PORT = 27500
    const val MAX_FRAME_SIZE = 4_000_000

    const val FLAG_VIDEO_MASK = 0x3
    const val FLAG_CONTROL = 0x100

    const val ACTION_DOWN = 0
    const val ACTION_MOVE = 1
    const val ACTION_UP = 2
    const val ACTION_CONTROL = 10

    const val TOUCH_PACKET_SIZE = 9
    const val MAX_CONTROL_BYTES = 65_536
}

data class HostEndpoint(val name: String, val host: String, val port: Int) {
    val displayName: String
        get() = name.removePrefix(Protocol.SERVICE_NAME_PREFIX).ifEmpty { name }
}

/**
 * Parses a numeric IPv4 address with an optional `:port` suffix (`1..65535`).
 *
 * Hostnames and IPv6 literals are rejected so connecting never stalls on DNS.
 */
fun parseManualEndpoint(input: String): HostEndpoint? {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return null

    val colonIdx = trimmed.indexOf(':')
    val hostPart: String
    val port: Int
    if (colonIdx == -1) {
        hostPart = trimmed
        port = Protocol.DEFAULT_PORT
    } else {
        // Reject multiple colons (e.g. IPv6 or malformed strings).
        if (trimmed.indexOf(':', colonIdx + 1) != -1) return null
        hostPart = trimmed.substring(0, colonIdx)
        val portStr = trimmed.substring(colonIdx + 1)
        if (portStr.isEmpty() || !portStr.all { it in '0'..'9' }) return null
        val parsedPort = portStr.toIntOrNull() ?: return null
        if (parsedPort !in 1..65535) return null
        port = parsedPort
    }

    if (!isValidIpv4(hostPart)) return null
    return HostEndpoint(name = hostPart, host = hostPart, port = port)
}

private fun isValidIpv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return false
        if (part.length > 1 && part[0] == '0') return false
        if (!part.all { it in '0'..'9' }) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..255) return false
    }
    return true
}

object TouchPacket {
    fun allocateBuffer(): ByteBuffer =
        ByteBuffer.allocate(Protocol.TOUCH_PACKET_SIZE).order(ByteOrder.BIG_ENDIAN)

    fun encode(action: Int, x: Float, y: Float, out: ByteBuffer) {
        out.clear()
        out.order(ByteOrder.BIG_ENDIAN)
        out.put(action.toByte())
        out.putFloat(x)
        out.putFloat(y)
        out.flip()
    }
}

data class NormalizedPoint(val x: Float, val y: Float)

object TouchNormalizer {
    fun normalize(coord: Float, size: Int): Float? {
        if (size <= 0 || !coord.isFinite()) return null
        return (coord / size.toFloat()).coerceIn(0f, 1f)
    }

    fun normalizePoint(x: Float, y: Float, width: Int, height: Int): NormalizedPoint? {
        val nx = normalize(x, width) ?: return null
        val ny = normalize(y, height) ?: return null
        return NormalizedPoint(nx, ny)
    }
}
