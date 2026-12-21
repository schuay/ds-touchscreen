// Copyright 2026 The ds-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.dstouchscreen

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlProtocolTest {

    @Test
    fun parseState_handlesIdleRunningPausedAndUnknownFields() {
        val json =
            """
            {
              "type": "state",
              "capabilities": ["library", "pause", "savestates"],
              "state": "running",
              "title": "Metroid: Samus Returns",
              "libraryRev": 7,
              "gameId": 3,
              "newestSaveEpochSec": 1734620000,
              "video": false,
              "futureField": 123
            }
            """
                .trimIndent()

        val parsed = ControlProtocol.parseServerMessage(json) as? ServerControlMessage.State
        assertNotNull(parsed)
        parsed!!
        assertEquals(setOf("library", "pause", "savestates"), parsed.capabilities)
        assertEquals(EmulationState.RUNNING, parsed.state)
        assertEquals("Metroid: Samus Returns", parsed.title)
        assertEquals(7L, parsed.libraryRev)
        assertEquals(3, parsed.gameId)
        assertEquals(1734620000L, parsed.newestSaveEpochSec)
        assertFalse(parsed.video)
    }

    @Test
    fun parseState_rejectsUnknownEmulationStateAndUnknownMessageType() {
        assertNull(ControlProtocol.parseServerMessage("""{"type":"state","state":"crashed"}"""))
        assertNull(ControlProtocol.parseServerMessage("""{"type":"future_event","x":1}"""))
        assertNull(ControlProtocol.parseServerMessage("""not-json"""))
    }

    @Test
    fun parseLibraryChunk_decodesIconsAndHandlesAbsentIconAndEmptyLibrary() {
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val b64 = Base64.getEncoder().encodeToString(fakePng)
        val json =
            """
            {
              "type": "library",
              "rev": 4,
              "index": 0,
              "count": 2,
              "games": [
                {
                  "id": 0,
                  "title": "Mario Kart 7",
                  "favorite": true,
                  "playTimeSec": 14520,
                  "iconPngB64": "$b64"
                },
                {
                  "id": 1,
                  "title": "Homebrew App",
                  "favorite": false,
                  "playTimeSec": 0
                }
              ]
            }
            """
                .trimIndent()

        val chunk = ControlProtocol.parseServerMessage(json) as? ServerControlMessage.LibraryChunk
        assertNotNull(chunk)
        chunk!!
        assertEquals(4L, chunk.rev)
        assertEquals(0, chunk.index)
        assertEquals(2, chunk.count)
        assertEquals(2, chunk.games.size)
        assertEquals("Mario Kart 7", chunk.games[0].title)
        assertTrue(chunk.games[0].favorite)
        assertEquals(14520L, chunk.games[0].playTimeSec)
        assertArrayEquals(fakePng, chunk.games[0].iconPngBytes)
        assertNull(chunk.games[1].iconPngBytes)

        val emptyChunk =
            ControlProtocol.parseServerMessage(
                """{"type":"library","rev":1,"index":0,"count":1,"games":[]}"""
            ) as? ServerControlMessage.LibraryChunk
        assertNotNull(emptyChunk)
        assertTrue(emptyChunk!!.games.isEmpty())

        // Out-of-bounds index/count must be rejected.
        assertNull(
            ControlProtocol.parseServerMessage(
                """{"type":"library","rev":1,"index":2,"count":2,"games":[]}"""
            )
        )
        assertNull(
            ControlProtocol.parseServerMessage(
                """{"type":"library","rev":1,"index":0,"count":0,"games":[]}"""
            )
        )
    }

    @Test
    fun parseResult_parsesSuccessAndFailureMessages() {
        val ok =
            ControlProtocol.parseServerMessage(
                """{"type":"result","id":12,"ok":true,"message":"Saved"}"""
            ) as? ServerControlMessage.Result
        assertEquals(ServerControlMessage.Result(12L, true, "Saved"), ok)

        val err =
            ControlProtocol.parseServerMessage("""{"type":"result","id":13,"ok":false}""")
                as? ServerControlMessage.Result
        assertEquals(ServerControlMessage.Result(13L, false, ""), err)

        assertNull(ControlProtocol.parseServerMessage("""{"type":"result","ok":true}"""))
    }

    @Test
    fun libraryChunkAssembler_reassemblesInOrderAndDiscardsStaleRev() {
        val assembler = LibraryChunkAssembler<String>()
        assertNull(assembler.onChunk(rev = 1L, index = 0, count = 3, items = listOf("a")))
        // New rev arrives mid-transfer -> partial rev 1 discarded.
        assertNull(assembler.onChunk(rev = 2L, index = 1, count = 2, items = listOf("y", "z")))
        // Duplicate delivery of index 1 must NOT trigger premature completion before index 0
        // arrives!
        assertNull(assembler.onChunk(rev = 2L, index = 1, count = 2, items = listOf("y", "z")))
        val completed = assembler.onChunk(rev = 2L, index = 0, count = 2, items = listOf("x"))
        assertEquals(2L to listOf("x", "y", "z"), completed)

        // Single-chunk empty library completes immediately.
        assertEquals(3L to emptyList<String>(), assembler.onChunk(3L, 0, 1, emptyList()))
    }

    @Test
    fun parseServerMessage_handlesNullStringsMalformedBase64NegativeGameIdAndSubSlices() {
        // Explicit JSON null in optional string fields must map to "" rather than "null".
        val nullResult =
            ControlProtocol.parseServerMessage(
                """{"type":"result","id":5,"ok":false,"message":null}"""
            ) as? ServerControlMessage.Result
        assertEquals(ServerControlMessage.Result(5L, false, ""), nullResult)

        val nullState =
            ControlProtocol.parseServerMessage("""{"type":"state","state":"idle","title":null}""")
                as? ServerControlMessage.State
        assertNotNull(nullState)
        assertEquals("", nullState!!.title)

        // Malformed Base64 in iconPngB64 falls back cleanly to null iconPngBytes.
        val badB64Chunk =
            ControlProtocol.parseServerMessage(
                """{"type":"library","rev":1,"index":0,"count":1,"games":[{"id":0,"title":null,"iconPngB64":"!!!not-base64!!!"}]}"""
            ) as? ServerControlMessage.LibraryChunk
        assertNotNull(badB64Chunk)
        assertEquals("", badB64Chunk!!.games[0].title)
        assertNull(badB64Chunk.games[0].iconPngBytes)

        // Negative game id in library chunk must be rejected.
        assertNull(
            ControlProtocol.parseServerMessage(
                """{"type":"library","rev":1,"index":0,"count":1,"games":[{"id":-1,"title":"Bad"}]}"""
            )
        )

        // Sub-slice ByteArray parsing (simulating scratch read buffer with trailing bytes).
        val validBytes =
            """{"type":"result","id":7,"ok":true,"message":"Saved"}"""
                .toByteArray(StandardCharsets.UTF_8)
        val padded = validBytes + "TRAILING_GARBAGE".toByteArray(StandardCharsets.UTF_8)
        val subParsed =
            ControlProtocol.parseServerMessage(padded, validBytes.size)
                as? ServerControlMessage.Result
        assertEquals(ServerControlMessage.Result(7L, true, "Saved"), subParsed)
    }

    @Test
    fun encodeCommandPacket_framesActionTenBigEndianLengthAndValidJson() {
        val commands =
            listOf(
                ClientCommand.Boot(id = 1L, rev = 7L, game = 3) to ControlProtocol.CAP_LIBRARY,
                ClientCommand.SetPaused(id = 2L, paused = true) to ControlProtocol.CAP_PAUSE,
                ClientCommand.SaveState(id = 3L) to ControlProtocol.CAP_SAVESTATES,
                ClientCommand.LoadState(id = 4L) to ControlProtocol.CAP_SAVESTATES,
                ClientCommand.Stop(id = 5L) to ControlProtocol.CAP_STOP,
                ClientCommand.Quit(id = 6L) to ControlProtocol.CAP_QUIT,
            )

        for ((cmd, expectedCap) in commands) {
            assertEquals(expectedCap, ControlProtocol.requiredCapability(cmd))
            val packet = ControlProtocol.encodeCommandPacket(cmd)
            assertNotNull(packet)
            packet!!
            assertEquals(Protocol.ACTION_CONTROL.toByte(), packet[0])
            val size = ByteBuffer.wrap(packet, 1, 4).order(ByteOrder.BIG_ENDIAN).int
            assertEquals(packet.size - 5, size)
            val parsed = JSONObject(String(packet, 5, size, StandardCharsets.UTF_8))
            assertEquals(cmd.id, parsed.getLong("id"))
            when (cmd) {
                is ClientCommand.Boot -> {
                    assertEquals("boot", parsed.getString("cmd"))
                    assertEquals(7L, parsed.getLong("rev"))
                    assertEquals(3, parsed.getInt("game"))
                }
                is ClientCommand.SetPaused -> {
                    assertEquals("set_paused", parsed.getString("cmd"))
                    assertTrue(parsed.getBoolean("paused"))
                }
                is ClientCommand.SaveState -> assertEquals("save_state", parsed.getString("cmd"))
                is ClientCommand.LoadState -> assertEquals("load_state", parsed.getString("cmd"))
                is ClientCommand.Stop -> assertEquals("stop", parsed.getString("cmd"))
                is ClientCommand.Quit -> assertEquals("quit", parsed.getString("cmd"))
            }
        }
    }

    @Test
    fun flagsAndFormattingHelpers_matchDesignRules() {
        assertTrue(ControlProtocol.isControlFrame(0x100))
        assertFalse(ControlProtocol.isControlFrame(0))
        assertFalse(ControlProtocol.hasUnknownVideoFlags(0))
        assertFalse(ControlProtocol.hasUnknownVideoFlags(1))
        assertFalse(ControlProtocol.hasUnknownVideoFlags(2))
        assertFalse(ControlProtocol.hasUnknownVideoFlags(3))
        assertTrue(ControlProtocol.hasUnknownVideoFlags(0x100))
        assertTrue(ControlProtocol.hasUnknownVideoFlags(0x4))

        assertEquals("New", ControlProtocol.formatPlayTime(0L))
        assertEquals("<1m", ControlProtocol.formatPlayTime(45L))
        assertEquals("12m", ControlProtocol.formatPlayTime(720L))
        assertEquals("4h", ControlProtocol.formatPlayTime(14_400L))
        assertEquals("4h 2m", ControlProtocol.formatPlayTime(14_520L))

        assertNull(ControlProtocol.formatSaveAge(0L, 1_000L))
        // Negative age (desktop clock ahead of device) clamps to "Just now".
        assertEquals("Just now", ControlProtocol.formatSaveAge(2_000L, 1_000L))
        assertEquals("Just now", ControlProtocol.formatSaveAge(1_000L, 1_059L))
        assertEquals("5m ago", ControlProtocol.formatSaveAge(1_000L, 1_300L))
        assertEquals("2h ago", ControlProtocol.formatSaveAge(1_000L, 8_200L))
        assertEquals("3d ago", ControlProtocol.formatSaveAge(1_000L, 260_200L))

        assertEquals(48, ControlProtocol.computePixelArtIconSizePx(32))
        assertEquals(48, ControlProtocol.computePixelArtIconSizePx(64))
        assertEquals(96, ControlProtocol.computePixelArtIconSizePx(96))
        assertEquals(144, ControlProtocol.computePixelArtIconSizePx(160))

        assertEquals(3, ControlProtocol.computeLibraryColumns(400))
        assertEquals(4, ControlProtocol.computeLibraryColumns(720))
        assertEquals(5, ControlProtocol.computeLibraryColumns(900))
    }
}
