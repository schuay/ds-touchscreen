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
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import cx.linke.dstouchscreen.ControlProtocol
import cx.linke.dstouchscreen.LibraryGame
import cx.linke.dstouchscreen.LibrarySnapshot
import cx.linke.dstouchscreen.R

class LibraryGridView
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    FrameLayout(context, attrs, defStyleAttr) {

    var onGameSelected: ((LibraryGame) -> Unit)? = null
    var onReturnToGame: (() -> Unit)? = null
    var onQuitHost: (() -> Unit)? = null
    var onSwitchHost: (() -> Unit)? = null

    private val hostTitleView: TextView
    private val gameCountView: TextView
    private val backToGameButton: Button
    private val quitHostButton: Button
    private val quitConfirm: TwoTapConfirm
    private val switchHostButton: Button
    private val gridView: GridView
    private val loadingCard: LinearLayout
    private val emptyCard: LinearLayout
    private val bootingScrim: FrameLayout
    private val bootingLabel: TextView

    private val adapter = GameTileAdapter()
    private var displayedSnapshot: LibrarySnapshot? = null
    private var activeGameId: Int = -1
    private var bootingGameTitle: String? = null

    init {
        setBackgroundColor(COLOR_BACKGROUND)
        isClickable = true
        isFocusable = true

        val rootColumn =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            }

        val header =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(10))
            }

        val titleColumn =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(12)
                    }
            }

        hostTitleView =
            TextView(context).apply {
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

        gameCountView =
            TextView(context).apply {
                setTextColor(COLOR_TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }

        titleColumn.addView(hostTitleView)
        titleColumn.addView(gameCountView)
        header.addView(titleColumn)

        backToGameButton =
            Button(context).apply {
                isAllCaps = false
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(240)
                minHeight = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(14), 0, dp(14), 0)
                background = createButtonDrawable(fillColor = COLOR_ACCENT, strokeColor = 0)
                visibility = View.GONE
                setOnClickListener {
                    if (bootingGameTitle == null) {
                        onReturnToGame?.invoke()
                    }
                }
            }
        header.addView(
            backToGameButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                marginEnd = dp(8)
            },
        )

        quitHostButton =
            Button(context).apply {
                isAllCaps = false
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(240)
                minHeight = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(14), 0, dp(14), 0)
                background =
                    createButtonDrawable(fillColor = COLOR_CARD, strokeColor = COLOR_CARD_BORDER)
                visibility = View.GONE
            }
        quitConfirm =
            TwoTapConfirm(quitHostButton, context.getString(R.string.quit_host_confirm)) {
                onQuitHost?.invoke()
            }
        header.addView(
            quitHostButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                marginEnd = dp(8)
            },
        )

        switchHostButton =
            Button(context).apply {
                text = context.getString(R.string.switch_host)
                isAllCaps = false
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                minHeight = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(14), 0, dp(14), 0)
                background =
                    createButtonDrawable(fillColor = COLOR_CARD, strokeColor = COLOR_CARD_BORDER)
                setOnClickListener { onSwitchHost?.invoke() }
            }
        header.addView(
            switchHostButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)),
        )

        rootColumn.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val contentArea =
            FrameLayout(context).apply {
                layoutParams =
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            }

        gridView =
            GridView(context).apply {
                numColumns = 3
                horizontalSpacing = dp(12)
                verticalSpacing = dp(12)
                stretchMode = GridView.STRETCH_COLUMN_WIDTH
                clipToPadding = false
                setPadding(dp(16), dp(4), dp(16), dp(16))
                selector = GradientDrawable().apply { setColor(0x00000000) }
                adapter = this@LibraryGridView.adapter
                setOnItemClickListener { _, _, position, _ ->
                    if (bootingGameTitle != null) return@setOnItemClickListener
                    val item =
                        this@LibraryGridView.adapter.getGame(position)
                            ?: return@setOnItemClickListener
                    onGameSelected?.invoke(item)
                }
            }
        contentArea.addView(
            gridView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        loadingCard =
            createCenteredInfoCard(
                showSpinner = true,
                title = context.getString(R.string.loading_library),
                subtitle = null,
            )
        contentArea.addView(
            loadingCard,
            LayoutParams(dp(340), LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )

        emptyCard =
            createCenteredInfoCard(
                showSpinner = false,
                title = context.getString(R.string.library_empty_title),
                subtitle = context.getString(R.string.library_empty_body),
            )
        emptyCard.visibility = View.GONE
        contentArea.addView(
            emptyCard,
            LayoutParams(dp(380), LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )

        rootColumn.addView(contentArea)
        addView(rootColumn)

        bootingScrim =
            FrameLayout(context).apply {
                setBackgroundColor(0x990B0D11.toInt())
                isClickable = true
                isFocusable = true
                visibility = View.GONE
            }
        val bootingCard =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = createCardDrawable(active = false)
                setPadding(dp(20), dp(16), dp(20), dp(16))
            }
        val spinner = ProgressBar(context).apply { isIndeterminate = true }
        bootingCard.addView(spinner, LinearLayout.LayoutParams(dp(22), dp(22)))
        bootingLabel =
            TextView(context).apply {
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams =
                    LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                        .apply { marginStart = dp(12) }
            }
        bootingCard.addView(bootingLabel)
        bootingScrim.addView(
            bootingCard,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
                .apply {
                    leftMargin = dp(24)
                    rightMargin = dp(24)
                },
        )
        addView(bootingScrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        updateColumnCount(MeasureSpec.getSize(widthMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun updateColumnCount(widthPx: Int) {
        if (widthPx <= 0) return
        val density = resources.displayMetrics.density.coerceAtLeast(0.5f)
        val usablePx = (widthPx - paddingLeft - paddingRight).coerceAtLeast(1)
        val widthDp = (usablePx / density).toInt()
        val cols = ControlProtocol.computeLibraryColumns(widthDp)
        if (gridView.numColumns != cols) {
            gridView.numColumns = cols
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != View.VISIBLE) {
            quitConfirm.reset()
        }
    }

    fun reset() {
        displayedSnapshot = null
        activeGameId = -1
        bootingGameTitle = null
        bootingScrim.visibility = View.GONE
        adapter.submit(emptyList(), -1)
    }

    fun bind(
        hostName: String,
        snapshot: LibrarySnapshot?,
        runningTitle: String?,
        activeGameId: Int,
        bootingTitle: String?,
        canQuit: Boolean,
        quitEnabled: Boolean,
    ) {
        hostTitleView.text = hostName
        this.bootingGameTitle = bootingTitle

        quitHostButton.visibility = if (canQuit) View.VISIBLE else View.GONE
        quitConfirm.label = context.getString(R.string.quit_host, hostName)
        quitHostButton.isEnabled = quitEnabled
        quitHostButton.alpha = if (quitEnabled) 1f else 0.45f

        if (runningTitle != null) {
            val displayTitle = runningTitle.ifBlank { context.getString(R.string.current_game) }
            backToGameButton.text = context.getString(R.string.back_to_game, displayTitle)
            backToGameButton.visibility = View.VISIBLE
        } else {
            backToGameButton.visibility = View.GONE
        }
        backToGameButton.isEnabled = bootingTitle == null

        if (bootingTitle != null) {
            bootingLabel.text = context.getString(R.string.starting_game, bootingTitle)
            bootingScrim.visibility = View.VISIBLE
        } else {
            bootingScrim.visibility = View.GONE
        }

        if (snapshot == null) {
            gameCountView.text = context.getString(R.string.loading_library)
            gridView.visibility = View.GONE
            emptyCard.visibility = View.GONE
            loadingCard.visibility = View.VISIBLE
            displayedSnapshot = null
            this.activeGameId = -1
            adapter.submit(emptyList(), -1)
            return
        }

        val count = snapshot.games.size
        gameCountView.text =
            if (count == 1) {
                context.getString(R.string.game_count_one)
            } else {
                context.getString(R.string.game_count_many, count)
            }

        loadingCard.visibility = View.GONE
        if (snapshot.games.isEmpty()) {
            gridView.visibility = View.GONE
            emptyCard.visibility = View.VISIBLE
            displayedSnapshot = snapshot
            this.activeGameId = -1
            adapter.submit(emptyList(), -1)
        } else {
            emptyCard.visibility = View.GONE
            gridView.visibility = View.VISIBLE
            if (displayedSnapshot !== snapshot || this.activeGameId != activeGameId) {
                displayedSnapshot = snapshot
                this.activeGameId = activeGameId
                adapter.submit(snapshot.games, activeGameId)
            }
        }
    }

    private fun createCenteredInfoCard(
        showSpinner: Boolean,
        title: String,
        subtitle: String?,
    ): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = createCardDrawable(active = false)
            setPadding(dp(24), dp(22), dp(24), dp(22))

            if (showSpinner) {
                val bar = ProgressBar(context).apply { isIndeterminate = true }
                addView(
                    bar,
                    LinearLayout.LayoutParams(dp(28), dp(28)).apply { bottomMargin = dp(12) },
                )
            }

            val titleView =
                TextView(context).apply {
                    text = title
                    gravity = Gravity.CENTER
                    setTextColor(if (subtitle == null) COLOR_TEXT_SECONDARY else COLOR_TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (subtitle == null) 15f else 16f)
                    if (subtitle != null) {
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    }
                }
            addView(titleView)

            if (subtitle != null) {
                val subView =
                    TextView(context).apply {
                        text = subtitle
                        gravity = Gravity.CENTER
                        setTextColor(COLOR_TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        layoutParams =
                            LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                )
                                .apply { topMargin = dp(8) }
                    }
                addView(subView)
            }
        }

    private fun createCardDrawable(active: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(16f)
            setColor(COLOR_CARD)
            setStroke(dp(if (active) 2 else 1), if (active) COLOR_ACCENT else COLOR_CARD_BORDER)
        }

    private fun createTileDrawable(active: Boolean): Drawable {
        val content = createCardDrawable(active)
        val mask =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(16f)
                setColor(0xFFFFFFFF.toInt())
            }
        return RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE), content, mask)
    }

    private fun createButtonDrawable(fillColor: Int, strokeColor: Int): Drawable {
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

    private inner class GameTileAdapter : BaseAdapter() {
        private var items: List<LibraryGame> = emptyList()
        private var currentActiveId: Int = -1

        fun submit(newItems: List<LibraryGame>, activeId: Int) {
            items = newItems
            currentActiveId = activeId
            notifyDataSetChanged()
        }

        fun getGame(position: Int): LibraryGame? = items.getOrNull(position)

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): Any = items[position]

        override fun getItemId(position: Int): Long = items[position].id.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: TileHolder
            val view: View
            if (convertView == null) {
                val root = FrameLayout(context).apply { setPadding(dp(12), dp(12), dp(12), dp(12)) }
                val column =
                    LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                val icon = PixelArtIconView(context)
                column.addView(
                    icon,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )

                val title =
                    TextView(context).apply {
                        setTextColor(COLOR_TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        gravity = Gravity.CENTER_HORIZONTAL
                        minLines = 2
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    }
                column.addView(
                    title,
                    LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                        .apply { topMargin = dp(8) },
                )

                val meta =
                    TextView(context).apply {
                        setTextColor(COLOR_TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        gravity = Gravity.CENTER_HORIZONTAL
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                column.addView(
                    meta,
                    LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                        .apply { topMargin = dp(4) },
                )

                root.addView(
                    column,
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
                )

                val star =
                    TextView(context).apply {
                        text = "\u2605"
                        setTextColor(COLOR_FAVORITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    }
                root.addView(
                    star,
                    LayoutParams(
                        LayoutParams.WRAP_CONTENT,
                        LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END,
                    ),
                )

                holder = TileHolder(root, icon, title, meta, star)
                root.tag = holder
                view = root
            } else {
                view = convertView
                holder = convertView.tag as TileHolder
            }

            val game = items[position]
            val isActive = game.id == currentActiveId
            if (holder.boundActive != isActive) {
                holder.boundActive = isActive
                holder.root.background = createTileDrawable(active = isActive)
            }
            holder.iconView.setIcon(game.icon, game.title)
            holder.titleView.text = game.title
            holder.starView.visibility = if (game.favorite) View.VISIBLE else View.GONE

            val playTimeText = ControlProtocol.formatPlayTime(game.playTimeSec)
            if (isActive) {
                holder.metaView.text = context.getString(R.string.playing_with_time, playTimeText)
                holder.metaView.setTextColor(COLOR_ACCENT)
            } else {
                holder.metaView.text = playTimeText
                holder.metaView.setTextColor(COLOR_TEXT_SECONDARY)
            }
            return view
        }
    }

    private class TileHolder(
        val root: FrameLayout,
        val iconView: PixelArtIconView,
        val titleView: TextView,
        val metaView: TextView,
        val starView: TextView,
        var boundActive: Boolean? = null,
    )

    private companion object {
        const val COLOR_BACKGROUND = 0xFF0B0D11.toInt()
        const val COLOR_CARD = 0xFF161920.toInt()
        const val COLOR_CARD_BORDER = 0xFF262B36.toInt()
        const val COLOR_RIPPLE = 0x26FFFFFF
        const val COLOR_ACCENT = 0xFF4C8DFF.toInt()
        const val COLOR_FAVORITE = 0xFFF5C451.toInt()
        const val COLOR_TEXT_PRIMARY = 0xFFF2F4F8.toInt()
        const val COLOR_TEXT_SECONDARY = 0xFFA0A8B8.toInt()
    }
}
