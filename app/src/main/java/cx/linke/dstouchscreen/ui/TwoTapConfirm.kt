// Copyright 2026 The ds-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.dstouchscreen.ui

import android.widget.Button

/** Runs [action] on the second tap; the first tap shows [confirmLabel] for a few seconds. */
internal class TwoTapConfirm(
    private val button: Button,
    private val confirmLabel: String,
    private val action: () -> Unit,
) {
    var label: String = button.text.toString()
        set(value) {
            field = value
            if (!armed) button.text = value
        }

    private var armed = false
    private val disarm = Runnable { reset() }

    init {
        button.setOnClickListener { onTap() }
    }

    fun reset() {
        button.removeCallbacks(disarm)
        armed = false
        button.text = label
    }

    private fun onTap() {
        if (armed) {
            reset()
            action()
        } else {
            armed = true
            button.text = confirmLabel
            button.postDelayed(disarm, CONFIRM_WINDOW_MS)
        }
    }

    private companion object {
        const val CONFIRM_WINDOW_MS = 3_000L
    }
}
