// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchCoalescerTest {

    @Test
    fun coalescesOnlyConsecutiveTailMoves() {
        val coalescer = TouchCoalescer()
        coalescer.enqueue(TouchEvent(Protocol.ACTION_DOWN, 0.1f, 0.2f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_MOVE, 0.2f, 0.3f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_MOVE, 0.4f, 0.5f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_MOVE, 0.8f, 0.9f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_UP, 0f, 0f))

        assertEquals(3, coalescer.size)
        assertEquals(TouchEvent(Protocol.ACTION_DOWN, 0.1f, 0.2f), coalescer.poll())
        assertEquals(TouchEvent(Protocol.ACTION_MOVE, 0.8f, 0.9f), coalescer.poll())
        assertEquals(TouchEvent(Protocol.ACTION_UP, 0f, 0f), coalescer.poll())
        assertNull(coalescer.poll())
        assertTrue(coalescer.isEmpty())
    }

    @Test
    fun preservesDownAndUpOrderAcrossMultipleGestures() {
        val coalescer = TouchCoalescer()
        coalescer.enqueue(TouchEvent(Protocol.ACTION_DOWN, 0.1f, 0.1f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_MOVE, 0.2f, 0.2f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_MOVE, 0.3f, 0.3f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_UP, 0f, 0f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_DOWN, 0.5f, 0.5f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_UP, 0f, 0f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_DOWN, 0.7f, 0.7f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_MOVE, 0.75f, 0.75f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_MOVE, 0.9f, 0.9f))

        assertEquals(
            listOf(
                TouchEvent(Protocol.ACTION_DOWN, 0.1f, 0.1f),
                TouchEvent(Protocol.ACTION_MOVE, 0.3f, 0.3f),
                TouchEvent(Protocol.ACTION_UP, 0f, 0f),
                TouchEvent(Protocol.ACTION_DOWN, 0.5f, 0.5f),
                TouchEvent(Protocol.ACTION_UP, 0f, 0f),
                TouchEvent(Protocol.ACTION_DOWN, 0.7f, 0.7f),
                TouchEvent(Protocol.ACTION_MOVE, 0.9f, 0.9f),
            ),
            buildList {
                while (!coalescer.isEmpty()) {
                    add(coalescer.poll()!!)
                }
            },
        )
    }

    @Test
    fun clearDropsPendingEvents() {
        val coalescer = TouchCoalescer()
        coalescer.enqueue(TouchEvent(Protocol.ACTION_DOWN, 0.5f, 0.5f))
        coalescer.enqueue(TouchEvent(Protocol.ACTION_MOVE, 0.6f, 0.6f))
        coalescer.clear()

        assertTrue(coalescer.isEmpty())
        assertEquals(0, coalescer.size)
        assertNull(coalescer.poll())
    }
}
