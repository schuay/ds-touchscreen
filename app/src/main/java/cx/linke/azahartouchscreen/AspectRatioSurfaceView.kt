// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceView

class AspectRatioSurfaceView
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    SurfaceView(context, attrs, defStyleAttr) {

    var onTouchInput: ((action: Int, x: Float, y: Float) -> Unit)? = null

    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private val leftExclusionRect = Rect()
    private val rightExclusionRect = Rect()
    private val exclusionRects = listOf(leftExclusionRect, rightExclusionRect)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
        val maxHeight = MeasureSpec.getSize(heightMeasureSpec)
        if (maxWidth == 0 || maxHeight == 0) {
            setMeasuredDimension(maxWidth, maxHeight)
            return
        }

        val targetRatio = ASPECT_WIDTH / ASPECT_HEIGHT
        val containerRatio = maxWidth.toFloat() / maxHeight.toFloat()
        val measuredWidth: Int
        val measuredHeight: Int
        if (containerRatio > targetRatio) {
            measuredHeight = maxHeight
            measuredWidth = (maxHeight * targetRatio).toInt()
        } else {
            measuredWidth = maxWidth
            measuredHeight = (maxWidth / targetRatio).toInt()
        }
        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return

        val density = resources.displayMetrics.density
        val exclusionHeight = minOf(h, (MAX_EXCLUSION_DP * density).toInt())
        val topY = (h - exclusionHeight) / 2
        val bottomY = topY + exclusionHeight
        val edgeWidth = minOf(w / 4, (EDGE_EXCLUSION_WIDTH_DP * density).toInt()).coerceAtLeast(1)

        leftExclusionRect.set(0, topY, edgeWidth, bottomY)
        rightExclusionRect.set(w - edgeWidth, topY, w, bottomY)
        systemGestureExclusionRects = exclusionRects
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0 || height <= 0) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pt =
                    TouchNormalizer.normalizePoint(event.getX(0), event.getY(0), width, height)
                        ?: return true
                activePointerId = event.getPointerId(0)
                onTouchInput?.invoke(Protocol.ACTION_DOWN, pt.x, pt.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Allow a new touch if a resting palm stayed down after primary lifted.
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    val idx = event.actionIndex
                    val pt =
                        TouchNormalizer.normalizePoint(
                            event.getX(idx),
                            event.getY(idx),
                            width,
                            height,
                        ) ?: return true
                    activePointerId = event.getPointerId(idx)
                    onTouchInput?.invoke(Protocol.ACTION_DOWN, pt.x, pt.y)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val pt =
                            TouchNormalizer.normalizePoint(
                                event.getX(idx),
                                event.getY(idx),
                                width,
                                height,
                            )
                        if (pt != null) {
                            onTouchInput?.invoke(Protocol.ACTION_MOVE, pt.x, pt.y)
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == activePointerId) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    onTouchInput?.invoke(Protocol.ACTION_UP, 0f, 0f)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    onTouchInput?.invoke(Protocol.ACTION_UP, 0f, 0f)
                }
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    onTouchInput?.invoke(Protocol.ACTION_UP, 0f, 0f)
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    fun resetTouch() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
    }

    fun cancelActiveTouch() {
        if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
            activePointerId = MotionEvent.INVALID_POINTER_ID
            onTouchInput?.invoke(Protocol.ACTION_UP, 0f, 0f)
        }
    }

    private companion object {
        const val ASPECT_WIDTH = 4f
        const val ASPECT_HEIGHT = 3f
        const val MAX_EXCLUSION_DP = 200f
        const val EDGE_EXCLUSION_WIDTH_DP = 48f
    }
}
