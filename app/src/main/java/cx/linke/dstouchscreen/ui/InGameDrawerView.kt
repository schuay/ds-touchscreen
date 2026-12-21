// Copyright 2026 The ds-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.dstouchscreen.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cx.linke.dstouchscreen.ControlProtocol
import cx.linke.dstouchscreen.EmulationState
import cx.linke.dstouchscreen.R
import cx.linke.dstouchscreen.ServerControlMessage

class InGameDrawerView
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    FrameLayout(context, attrs, defStyleAttr) {

    var onDismiss: (() -> Unit)? = null
    var onTogglePause: ((wantPaused: Boolean) -> Unit)? = null
    var onSaveState: (() -> Unit)? = null
    var onLoadState: (() -> Unit)? = null
    var onSwitchGame: (() -> Unit)? = null
    var onStopGame: (() -> Unit)? = null
    var onQuitHost: (() -> Unit)? = null
    var onSwitchHost: (() -> Unit)? = null

    private val titleView: TextView
    private val statusPillView: TextView
    private val noVideoView: TextView
    private val pauseButton: Button
    private val saveStateButton: Button
    private val loadStateButton: Button
    private val switchGameButton: Button
    private val stopGameButton: Button
    private val quitHostButton: Button
    private val switchHostButton: Button
    private val stopConfirm: TwoTapConfirm
    private val quitConfirm: TwoTapConfirm

    private var currentPaused: Boolean = false

    init {
        setBackgroundColor(COLOR_SCRIM)
        isClickable = true
        isFocusable = true
        setOnClickListener { onDismiss?.invoke() }

        val scrollView =
            ScrollView(context).apply {
                isFillViewport = true
                clipToPadding = false
                setOnClickListener { onDismiss?.invoke() }
            }

        val centerContainer =
            FrameLayout(context).apply {
                setPadding(dp(16), dp(16), dp(16), dp(16))
                setOnClickListener { onDismiss?.invoke() }
            }

        val card =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dpF(16f)
                        setColor(COLOR_CARD)
                        setStroke(dp(1), COLOR_CARD_BORDER)
                    }
                setPadding(dp(20), dp(18), dp(20), dp(18))
                isClickable = true
                isFocusable = true
            }

        val headerRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

        titleView =
            TextView(context).apply {
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(10)
                    }
            }
        headerRow.addView(titleView)

        statusPillView =
            TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }
        headerRow.addView(statusPillView)
        card.addView(headerRow)

        noVideoView =
            TextView(context).apply {
                text = context.getString(R.string.no_video)
                setTextColor(COLOR_TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                visibility = View.GONE
            }
        card.addView(
            noVideoView,
            LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                .apply { topMargin = dp(6) },
        )

        pauseButton =
            createActionButton(primary = true).apply {
                setOnClickListener { onTogglePause?.invoke(!currentPaused) }
            }
        card.addView(pauseButton, buttonLayoutParams(topMarginDp = 16))

        saveStateButton =
            createActionButton(primary = false).apply {
                text = context.getString(R.string.save_state)
                setOnClickListener { onSaveState?.invoke() }
            }
        card.addView(saveStateButton, buttonLayoutParams(topMarginDp = 10))

        loadStateButton =
            createActionButton(primary = false).apply {
                setOnClickListener { onLoadState?.invoke() }
            }
        card.addView(loadStateButton, buttonLayoutParams(topMarginDp = 8))

        switchGameButton =
            createActionButton(primary = false).apply {
                text = context.getString(R.string.switch_game)
                setOnClickListener { onSwitchGame?.invoke() }
            }
        card.addView(switchGameButton, buttonLayoutParams(topMarginDp = 14))

        stopGameButton =
            createActionButton(primary = false).apply {
                text = context.getString(R.string.stop_game)
            }
        stopConfirm =
            TwoTapConfirm(stopGameButton, context.getString(R.string.stop_game_confirm)) {
                onStopGame?.invoke()
            }
        card.addView(stopGameButton, buttonLayoutParams(topMarginDp = 8))

        quitHostButton = createActionButton(primary = false)
        quitConfirm =
            TwoTapConfirm(quitHostButton, context.getString(R.string.quit_host_confirm)) {
                onQuitHost?.invoke()
            }
        card.addView(quitHostButton, buttonLayoutParams(topMarginDp = 8))

        switchHostButton =
            createActionButton(primary = false).apply {
                text = context.getString(R.string.switch_host)
                setOnClickListener { onSwitchHost?.invoke() }
            }
        card.addView(switchHostButton, buttonLayoutParams(topMarginDp = 8))

        centerContainer.addView(
            card,
            LayoutParams(dp(340), LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        scrollView.addView(
            centerContainer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun bind(
        hostName: String,
        state: ServerControlMessage.State,
        pausePending: Boolean,
        savePending: Boolean,
        loadPending: Boolean,
        stopOrQuitPending: Boolean,
        nowEpochSec: Long = System.currentTimeMillis() / 1_000L,
    ) {
        titleView.text = state.title.ifBlank { context.getString(R.string.current_game) }
        noVideoView.visibility = if (state.video) View.GONE else View.VISIBLE

        val paused = state.state == EmulationState.PAUSED
        currentPaused = paused
        if (paused) {
            statusPillView.text = context.getString(R.string.status_paused)
            statusPillView.setTextColor(COLOR_FAVORITE)
            statusPillView.background = createPillBackground(0x26F5C451)
        } else {
            statusPillView.text = context.getString(R.string.status_running)
            statusPillView.setTextColor(COLOR_CONFIRMATION)
            statusPillView.background = createPillBackground(0x2638D399)
        }

        val caps = state.capabilities
        if (ControlProtocol.CAP_PAUSE in caps) {
            pauseButton.visibility = View.VISIBLE
            pauseButton.text =
                context.getString(if (paused) R.string.resume_game else R.string.pause_game)
            setButtonEnabled(pauseButton, !pausePending, primary = true)
        } else {
            pauseButton.visibility = View.GONE
        }

        if (ControlProtocol.CAP_SAVESTATES in caps) {
            saveStateButton.visibility = View.VISIBLE
            loadStateButton.visibility = View.VISIBLE

            val savestateBusy = savePending || loadPending
            setButtonEnabled(saveStateButton, !savestateBusy, primary = false)

            val saveAge = ControlProtocol.formatSaveAge(state.newestSaveEpochSec, nowEpochSec)
            if (saveAge != null) {
                loadStateButton.text = context.getString(R.string.load_state_with_age, saveAge)
                setButtonEnabled(loadStateButton, !savestateBusy, primary = false)
            } else {
                loadStateButton.text = context.getString(R.string.load_state)
                setButtonEnabled(loadStateButton, false, primary = false)
            }
        } else {
            saveStateButton.visibility = View.GONE
            loadStateButton.visibility = View.GONE
        }

        switchGameButton.visibility =
            if (ControlProtocol.CAP_LIBRARY in caps) View.VISIBLE else View.GONE

        stopGameButton.visibility =
            if (ControlProtocol.CAP_STOP in caps) View.VISIBLE else View.GONE
        setButtonEnabled(stopGameButton, !stopOrQuitPending, primary = false)

        quitHostButton.visibility =
            if (ControlProtocol.CAP_QUIT in caps) View.VISIBLE else View.GONE
        quitConfirm.label = context.getString(R.string.quit_host, hostName)
        setButtonEnabled(quitHostButton, !stopOrQuitPending, primary = false)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != View.VISIBLE) {
            stopConfirm.reset()
            quitConfirm.reset()
        }
    }

    private fun setButtonEnabled(button: Button, enabled: Boolean, primary: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.45f
        button.setTextColor(
            if (primary) {
                0xFFFFFFFF.toInt()
            } else {
                COLOR_TEXT_PRIMARY
            }
        )
    }

    private fun createActionButton(primary: Boolean): Button =
        Button(context).apply {
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(if (primary) 0xFFFFFFFF.toInt() else COLOR_TEXT_PRIMARY)
            minHeight = dp(46)
            minimumHeight = dp(46)
            setPadding(dp(16), 0, dp(16), 0)
            background =
                if (primary) {
                    createButtonBackground(fillColor = COLOR_ACCENT, strokeColor = 0)
                } else {
                    createButtonBackground(
                        fillColor = 0xFF202531.toInt(),
                        strokeColor = COLOR_CARD_BORDER,
                    )
                }
        }

    private fun buttonLayoutParams(topMarginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)).apply {
            topMargin = dp(topMarginDp)
        }

    private fun createPillBackground(fillColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(999f)
            setColor(fillColor)
        }

    private fun createButtonBackground(fillColor: Int, strokeColor: Int): Drawable {
        val content =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(10f)
                setColor(fillColor)
                if (strokeColor != 0) {
                    setStroke(dp(1), strokeColor)
                }
            }
        val mask =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(10f)
                setColor(0xFFFFFFFF.toInt())
            }
        return RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE), content, mask)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val COLOR_SCRIM = 0xA6000000.toInt()
        const val COLOR_CARD = 0xFF161920.toInt()
        const val COLOR_CARD_BORDER = 0xFF262B36.toInt()
        const val COLOR_RIPPLE = 0x26FFFFFF
        const val COLOR_ACCENT = 0xFF4C8DFF.toInt()
        const val COLOR_FAVORITE = 0xFFF5C451.toInt()
        const val COLOR_CONFIRMATION = 0xFF38D399.toInt()
        const val COLOR_TEXT_PRIMARY = 0xFFF2F4F8.toInt()
        const val COLOR_TEXT_SECONDARY = 0xFFA0A8B8.toInt()
    }
}
