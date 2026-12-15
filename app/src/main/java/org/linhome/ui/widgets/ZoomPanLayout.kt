/*
 * Copyright (c) 2026 Adonis Open Contributors.
 *
 * This file is part of Adonis Open (fork of linhome-android).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package org.linhome.ui.widgets

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import org.linhome.R
import org.linhome.customisation.Customisation
import org.linhome.customisation.Texts
import org.linhome.utils.DialogUtil
import org.linhome.utils.ZoomArea

/**
 * A door's picture (call video or camera) that zooms: pinch to zoom, drag to move a zoomed picture, double tap to
 * zoom in or back out. With a [ZoomArea] (the door's `zoom_area`) a button in the top corner switches between that
 * area and the whole picture, and the picture can open on it.
 *
 * The first child is the picture: it is scaled and moved, this layout clips it to its rounded corners. Touches on the
 * picture stay here (the picture itself takes none). A long press on a zoomed picture copies the area it shows in
 * the `zoom_area` form, to set it on the site.
 */
class ZoomPanLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private val density = resources.displayMetrics.density
    private val radius = Customisation.themeConfig.getFloat("arbitrary-values", "video_view_corner_radius", 20.0f) * density

    private var area: ZoomArea? = null
    private var openZoomed = false
    private var openedZoomed = false

    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private var animator: ValueAnimator? = null

    private val toggle = ImageView(context).apply {
        val size = (36 * density).toInt()
        layoutParams = LayoutParams(size, size, Gravity.TOP or Gravity.END).apply {
            val margin = (8 * density).toInt()
            setMargins(margin, margin, margin, margin)
        }
        val padding = (7 * density).toInt()
        setPadding(padding, padding, padding, padding)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(0x8C, 0, 0, 0))
        }
        setColorFilter(Color.WHITE)
        visibility = View.GONE
        setOnClickListener { toggleZoom() }
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            animator?.cancel()
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val newScale = ZoomArea.clampScale(scale * detector.scaleFactor)
            val factor = newScale / scale
            // Keep the point under the fingers where it is.
            apply(newScale, detector.focusX - (detector.focusX - tx) * factor, detector.focusY - (detector.focusY - ty) * factor)
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (scale <= 1f || scaleDetector.isInProgress) return false
            apply(scale, tx - distanceX, ty - distanceY)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            when {
                zoomed() -> animateTo(1f, 0f, 0f)
                area != null -> animateToArea()
                else -> {
                    val target = 2.5f
                    animateTo(target, width / 2f - e.x * target, height / 2f - e.y * target)
                }
            }
            return true
        }

    }).apply {
        // The copy below waits longer than a system long press: a finger resting on the picture must not copy.
        setIsLongpressEnabled(false)
    }

    /** Where the finger went down for a hold ([HOLD_TO_COPY_MS] without moving copies the zoom area); null when none. */
    private var holdStart: android.graphics.PointF? = null
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private val copyZoomArea = Runnable {
        holdStart = null
        if (!zoomed()) return@Runnable
        val shown = ZoomArea.visible(width.toFloat(), height.toFloat(), scale, tx, ty)?.toString() ?: return@Runnable
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("zoom_area", shown))
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        DialogUtil.toast("zoom_area_copied", oneArg = shown)
    }

    /** Starts, keeps or cancels the hold that copies the zoom area: one still finger on a zoomed picture. */
    private fun trackHold(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelHold()
                if (zoomed()) {
                    holdStart = android.graphics.PointF(event.x, event.y)
                    postDelayed(copyZoomArea, HOLD_TO_COPY_MS)
                }
            }
            MotionEvent.ACTION_MOVE -> holdStart?.let {
                if (Math.hypot((event.x - it.x).toDouble(), (event.y - it.y).toDouble()) > touchSlop) cancelHold()
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> cancelHold()
        }
    }

    private fun cancelHold() {
        holdStart = null
        removeCallbacks(copyZoomArea)
    }

    override fun onDetachedFromWindow() {
        cancelHold()
        super.onDetachedFromWindow()
    }

    init {
        clipChildren = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        clipToOutline = true
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        addToggle()
    }

    /** The door's zoom area and whether the picture opens on it; null for none (pinch and double tap still zoom). */
    fun setZoomArea(zoomArea: ZoomArea?, startZoomed: Boolean) {
        addToggle()
        area = zoomArea
        openZoomed = startZoomed && zoomArea != null
        openedZoomed = false
        if (openZoomed && width > 0 && height > 0) openZoomedOnce() else updateToggle()
    }

    private fun addToggle() {
        if (toggle.parent == null) addView(toggle)
        toggle.bringToFront()
    }

    private fun content(): View? = (0 until childCount).map(::getChildAt).firstOrNull { it !== toggle }

    private fun zoomed() = scale > 1.01f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (openZoomed && !openedZoomed) {
            post { openZoomedOnce() }
        } else if (oldw > 0 && oldh > 0) {
            // The same part of the picture, in the new size.
            apply(scale, tx * w / oldw, ty * h / oldh)
        }
    }

    private fun openZoomedOnce() {
        val zoomArea = area ?: return
        if (openedZoomed || width <= 0 || height <= 0) return
        openedZoomed = true
        val t = zoomArea.transform(width.toFloat(), height.toFloat())
        apply(t.scale, t.translateX, t.translateY)
    }

    private fun toggleZoom() {
        if (zoomed()) animateTo(1f, 0f, 0f) else animateToArea()
    }

    private fun animateToArea() {
        val t = area?.transform(width.toFloat(), height.toFloat()) ?: return
        animateTo(t.scale, t.translateX, t.translateY)
    }

    private fun animateTo(targetScale: Float, targetX: Float, targetY: Float) {
        animator?.cancel()
        val fromScale = scale
        val fromX = tx
        val fromY = ty
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                apply(fromScale + (targetScale - fromScale) * f, fromX + (targetX - fromX) * f, fromY + (targetY - fromY) * f)
            }
            start()
        }
    }

    private fun apply(newScale: Float, newX: Float, newY: Float) {
        scale = ZoomArea.clampScale(newScale)
        tx = ZoomArea.clampTranslation(newX, width.toFloat(), scale)
        ty = ZoomArea.clampTranslation(newY, height.toFloat(), scale)
        content()?.let {
            it.pivotX = 0f
            it.pivotY = 0f
            it.scaleX = scale
            it.scaleY = scale
            it.translationX = tx
            it.translationY = ty
        }
        updateToggle()
    }

    private fun updateToggle() {
        val show = area != null || zoomed()
        toggle.visibility = if (show) View.VISIBLE else View.GONE
        toggle.setImageResource(if (zoomed()) R.drawable.ic_zoom_out else R.drawable.ic_zoom_in)
        toggle.contentDescription = Texts.get(if (zoomed()) "zoom_whole_picture" else "zoom_in_area")
    }

    /** The current gesture started on the corner button: it is the button's, start to end. */
    private var touchOnToggle = false

    // The toggle takes its own taps; every other touch zooms or moves the picture.
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            touchOnToggle = toggle.visibility == View.VISIBLE &&
                ev.x >= toggle.left && ev.x <= toggle.right && ev.y >= toggle.top && ev.y <= toggle.bottom
        }
        return !touchOnToggle
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        trackHold(event)
        if (zoomed() || event.pointerCount > 1) parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    companion object {
        /** How long a still finger rests on a zoomed picture before its area is copied (a system long press is ~0.5 s). */
        const val HOLD_TO_COPY_MS = 2000L
    }
}
