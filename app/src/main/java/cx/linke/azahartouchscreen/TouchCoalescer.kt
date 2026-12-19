// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

data class TouchEvent(val action: Int, val x: Float, val y: Float)

/**
 * Tail-coalescing touch queue.
 *
 * Consecutive `ACTION_MOVE` events at the tail are coalesced in place to keep latency minimal,
 * while `ACTION_DOWN` and `ACTION_UP` are never dropped or reordered.
 */
class TouchCoalescer {
    private val queue = ArrayDeque<TouchEvent>()

    val size: Int
        get() = queue.size

    fun isEmpty(): Boolean = queue.isEmpty()

    fun enqueue(event: TouchEvent) {
        if (
            event.action == Protocol.ACTION_MOVE &&
                queue.lastOrNull()?.action == Protocol.ACTION_MOVE
        ) {
            queue[queue.lastIndex] = event
        } else {
            queue.addLast(event)
        }
    }

    fun poll(): TouchEvent? = queue.removeFirstOrNull()

    fun clear() {
        queue.clear()
    }
}
