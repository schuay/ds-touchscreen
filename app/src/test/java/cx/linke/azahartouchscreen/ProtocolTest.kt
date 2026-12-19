// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolTest {

    @Test
    fun parseManualEndpoint_acceptsValidIpv4WithDefaultPort() {
        val ep = parseManualEndpoint("192.168.1.42")
        assertEquals(HostEndpoint("192.168.1.42", "192.168.1.42", Protocol.DEFAULT_PORT), ep)
    }

    @Test
    fun parseManualEndpoint_acceptsValidIpv4WithExplicitPortAndTrimming() {
        assertEquals(HostEndpoint("10.0.0.5", "10.0.0.5", 1), parseManualEndpoint("  10.0.0.5:1  "))
        assertEquals(
            HostEndpoint("172.16.0.1", "172.16.0.1", 65535),
            parseManualEndpoint("172.16.0.1:65535"),
        )
        assertEquals(HostEndpoint("0.0.0.0", "0.0.0.0", 27500), parseManualEndpoint("0.0.0.0"))
        assertEquals(
            HostEndpoint("255.255.255.255", "255.255.255.255", 8080),
            parseManualEndpoint("255.255.255.255:8080"),
        )
    }

    @Test
    fun parseManualEndpoint_rejectsInvalidInputsAndHostnames() {
        val invalid =
            listOf(
                "",
                "   ",
                "localhost",
                "desktop.local",
                "desktop.local:27500",
                "example.com",
                "::1",
                "[::1]:27500",
                "fe80::1",
                "192.168.1",
                "192.168.1.2.3",
                "256.0.0.1",
                "192.168.1.999",
                "192.168.01.1",
                "00.1.2.3",
                "-1.0.0.1",
                "192.168.1.1:",
                "192.168.1.1:0",
                "192.168.1.1:65536",
                "192.168.1.1:-5",
                "192.168.1.1:abc",
                "192.168.1.1:27500:1",
                "192.168.1.1 ",
            )
        for (input in invalid) {
            if (input == "192.168.1.1 ") {
                assertNotNull("trailing space should trim cleanly", parseManualEndpoint(input))
            } else {
                assertNull("Expected null for '$input'", parseManualEndpoint(input))
            }
        }
    }

    @Test
    fun hostEndpoint_displayNameStripsAzaharPrefix() {
        assertEquals("desktop", HostEndpoint("Azahar-desktop", "192.168.1.10", 27500).displayName)
        assertEquals(
            "192.168.1.10",
            HostEndpoint("192.168.1.10", "192.168.1.10", 27500).displayName,
        )
        assertEquals("Azahar-", HostEndpoint("Azahar-", "192.168.1.10", 27500).displayName)
    }

    @Test
    fun touchPacket_encodesNineByteBigEndianAndReusesBuffer() {
        val buf = TouchPacket.allocateBuffer()

        TouchPacket.encode(Protocol.ACTION_DOWN, 0.25f, 0.75f, buf)
        assertEquals(Protocol.TOUCH_PACKET_SIZE, buf.remaining())
        val first = buf.array().copyOf()
        assertEquals(Protocol.ACTION_DOWN.toByte(), first[0])
        assertEquals(0.25f, ByteBuffer.wrap(first, 1, 4).order(ByteOrder.BIG_ENDIAN).float, 0f)
        assertEquals(0.75f, ByteBuffer.wrap(first, 5, 4).order(ByteOrder.BIG_ENDIAN).float, 0f)

        // Reuse the same buffer for a second packet.
        TouchPacket.encode(Protocol.ACTION_UP, 0f, 1f, buf)
        assertEquals(Protocol.TOUCH_PACKET_SIZE, buf.remaining())
        val second = buf.array().copyOf()
        assertEquals(Protocol.ACTION_UP.toByte(), second[0])
        assertEquals(0f, ByteBuffer.wrap(second, 1, 4).order(ByteOrder.BIG_ENDIAN).float, 0f)
        assertEquals(1f, ByteBuffer.wrap(second, 5, 4).order(ByteOrder.BIG_ENDIAN).float, 0f)
    }

    @Test
    fun touchNormalizer_clampsValidCoordsAndGuardsInvalidInputs() {
        val mid = TouchNormalizer.normalizePoint(160f, 120f, 320, 240)
        assertEquals(NormalizedPoint(0.5f, 0.5f), mid)

        val clamped = TouchNormalizer.normalizePoint(-50f, 999f, 320, 240)
        assertEquals(NormalizedPoint(0f, 1f), clamped)

        assertNull(TouchNormalizer.normalizePoint(10f, 10f, 0, 240))
        assertNull(TouchNormalizer.normalizePoint(10f, 10f, 320, 0))
        assertNull(TouchNormalizer.normalizePoint(10f, 10f, -1, 240))
        assertNull(TouchNormalizer.normalizePoint(Float.NaN, 10f, 320, 240))
        assertNull(TouchNormalizer.normalizePoint(10f, Float.POSITIVE_INFINITY, 320, 240))
        assertNull(TouchNormalizer.normalizePoint(Float.NEGATIVE_INFINITY, 10f, 320, 240))
    }

    @Test
    fun selectIpv4Address_prefersLanIpv4OverIpv6LoopbackAndLinkLocal() {
        val ipv6 = InetAddress.getByName("fe80::1")
        val loopback = InetAddress.getByName("127.0.0.1")
        val linkLocal = InetAddress.getByName("169.254.10.20")
        val lan = InetAddress.getByName("192.168.1.50")

        assertEquals("192.168.1.50", selectIpv4Address(listOf(ipv6, loopback, linkLocal, lan)))
        assertEquals("127.0.0.1", selectIpv4Address(listOf(ipv6, loopback, linkLocal)))
        assertNull(selectIpv4Address(listOf(ipv6)))
        assertNull(selectIpv4Address(emptyList()))
    }
}
