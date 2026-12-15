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

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import org.linhome.R
import org.linhome.customisation.Customisation
import org.linhome.customisation.Texts
import org.linhome.utils.DialogUtil
import org.linhome.utils.ZoomArea
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A door's picture (call video or camera) that zooms: pinch to zoom, drag to move a zoomed picture, double tap to
 * zoom in or back out. With a [ZoomArea] (the door's `zoom_area`) a button in the top corner switches between that
 * area and the whole picture, and the picture can open on it.
 *
 * It sizes itself: the picture's shape ([pictureRatio]), as large as fits, at most [widthFraction] of the width it is
 * given. On the zoom area the box takes the area's shape instead, the whole width, as tall as the area needs and the
 * space allows. When either is more than the space, [onRoomWanted] lets the screen make room (hide the door's name and
 * address), and what still doesn't fit is shown smaller, never cut.
 *
 * The first child is the picture: it is scaled and moved, this layout clips it to its rounded corners. Touches on the
 * picture stay here (the picture itself takes none). A long, still press on a zoomed picture copies the area it shows
 * in the `zoom_area` form, to set it on the site.
 */
class ZoomPanLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private val density = resources.displayMetrics.density
    private val radius = Customisation.themeConfig.getFloat("arbitrary-values", "video_view_corner_radius", 20.0f) * density

    /** The picture's shape (width / height): 4:3 as a door's video, or what a camera reports. */
    var pictureRatio = 4f / 3f
        set(value) {
            if (value <= 0f || value.isNaN() || abs(value - field) < 0.01f) return
            field = value
            if (atArea) fitAreaOnLayout = true
            requestLayout()
        }

    /** The share of the width it is given that the box may take (1 when its parent already has the right width). */
    var widthFraction = 1f
        set(value) {
            field = value
            requestLayout()
        }

    /**
     * Called with true when the box, in the zoom area's shape, needs more height than it has (the screen hides the
     * door's name and address to give it more), and with false when it is back to the picture's shape.
     */
    var onRoomWanted: ((Boolean) -> Unit)? = null
    private var roomWanted = false
    /**
     * The picture itself, unzoomed, is short of height for the whole width: the room stays taken while this screen
     * lasts (giving it back would make the picture fit again and ask once more, back and forth).
     */
    private var pictureNeedsRoom = false

    private var area: ZoomArea? = null
    private var openZoomed = false
    private var openedZoomed = false

    /** 0: the box has the picture's shape; 1: the zoom area's (in between while it changes). */
    private var shape = 0f
    /** The picture shows the zoom area as the button or the door's settings put it (not moved since by a finger). */
    private var atArea = false
    /** Fit the picture on the zoom area at the next layout (the box has just taken its shape). */
    private var fitAreaOnLayout = false
    /** What to do once the screen has made room (see [onRoomWanted]). */
    private var afterRoom: (() -> Unit)? = null

    /** The space the box may use, from the last measure. */
    private var maxBoxWidth = 0f
    private var maxBoxHeight = 0f
    /** The picture's size at scale 1: as wide as the box, in its own shape. */
    private var pictureWidth = 0f
    private var pictureHeight = 0f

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
            atArea = false
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val newScale = ZoomArea.clampScale(scale * detector.scaleFactor)
            val factor = newScale / scale
            // Keep the point under the fingers where it is.
            apply(newScale, detector.focusX - (detector.focusX - tx) * factor, detector.focusY - (detector.focusY - ty) * factor)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            // Pinched back to the whole picture: the box goes back to the picture's shape too.
            if (!zoomed() && shape > 0f) showWhole()
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (scale <= 1f || scaleDetector.isInProgress) return false
            atArea = false
            apply(scale, tx - distanceX, ty - distanceY)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            when {
                zoomed() || shape > 0f -> showWhole()
                area != null -> showArea(animate = true)
                else -> {
                    // The point tapped, in the middle, 2.5 times larger.
                    val target = 2.5f
                    val px = (e.x - tx) / scale
                    val py = (e.y - ty) / scale
                    animateTo(target, width / 2f - px * target, height / 2f - py * target, shape)
                }
            }
            return true
        }

    }).apply {
        // The copy below waits longer than a system long press: a finger resting on the picture must not copy.
        setIsLongpressEnabled(false)
    }

    /** Where the finger went down for a hold ([HOLD_TO_COPY_MS] without moving copies the zoom area); null when none. */
    private var holdStart: PointF? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val copyZoomArea = Runnable {
        holdStart = null
        if (!zoomed()) return@Runnable
        val shown = ZoomArea.visible(pictureWidth, pictureHeight, width.toFloat(), height.toFloat(), scale, tx, ty)?.toString()
            ?: return@Runnable
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("zoom_area", shown))
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        DialogUtil.toast("zoom_area_copied", oneArg = shown)
    }

    /** Starts, keeps or cancels the hold that copies the zoom area: one still finger on a zoomed picture. */
    private fun trackHold(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelHold()
                if (zoomed()) {
                    holdStart = PointF(event.x, event.y)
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
        animator?.cancel()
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
        if (zoomArea == null && shape > 0f) {
            shape = 0f
            atArea = false
            giveBackRoom()
            requestLayout()
        }
        if (openZoomed && width > 0 && height > 0) openZoomedOnce() else updateToggle()
    }

    private fun addToggle() {
        if (toggle.parent == null) addView(toggle)
        toggle.bringToFront()
    }

    private fun content(): View? = (0 until childCount).map(::getChildAt).firstOrNull { it !== toggle }

    private fun zoomed() = scale > 1.01f

    // ---------- size ----------

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val givenWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) resources.displayMetrics.widthPixels
            else MeasureSpec.getSize(widthMeasureSpec)
        maxBoxWidth = givenWidth * widthFraction
        maxBoxHeight = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) Float.MAX_VALUE
            else MeasureSpec.getSize(heightMeasureSpec).toFloat()

        // The picture's shape, as large as fits.
        var boxWidth = min(maxBoxWidth, maxBoxHeight * pictureRatio)
        var boxHeight = boxWidth / pictureRatio
        val zoomArea = area
        if (zoomArea != null && shape > 0f) {
            // The area's shape: the whole width, as tall as the area needs and the space allows.
            val areaHeight = min(maxBoxWidth / zoomArea.ratio(pictureRatio), maxBoxHeight)
            boxWidth += (maxBoxWidth - boxWidth) * shape
            boxHeight += (areaHeight - boxHeight) * shape
        }
        pictureWidth = boxWidth
        pictureHeight = boxWidth / pictureRatio

        val boxWidthSpec = MeasureSpec.makeMeasureSpec(boxWidth.roundToInt(), MeasureSpec.EXACTLY)
        val boxHeightSpec = MeasureSpec.makeMeasureSpec(boxHeight.roundToInt(), MeasureSpec.EXACTLY)
        val picture = content()
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            if (child === picture) {
                child.measure(
                    MeasureSpec.makeMeasureSpec(pictureWidth.roundToInt(), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(pictureHeight.roundToInt(), MeasureSpec.EXACTLY)
                )
            } else {
                measureChildWithMargins(child, boxWidthSpec, 0, boxHeightSpec, 0)
            }
        }
        setMeasuredDimension(boxWidth.roundToInt(), boxHeight.roundToInt())
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (width <= 0 || height <= 0) return
        if (!pictureNeedsRoom && onRoomWanted != null && maxBoxWidth / pictureRatio > maxBoxHeight + 1f) {
            // Narrower than it may be for lack of height: the door's name and address make room for the width.
            pictureNeedsRoom = true
            if (!roomWanted) {
                roomWanted = true
                post { onRoomWanted?.invoke(true) }
            }
        }
        afterRoom?.let {
            afterRoom = null
            post(it)
            return
        }
        if (openZoomed && !openedZoomed) {
            post { openZoomedOnce() }
        } else if (fitAreaOnLayout) {
            fitAreaOnLayout = false
            fitArea()
        } else if (animator?.isRunning != true) {
            // The same picture in the new size (or its gap closed).
            apply(scale, tx, ty)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && oldw > 0 && oldh > 0 && animator?.isRunning != true) {
            if (atArea && shape >= 1f) fitAreaOnLayout = true else {
                // The same part of the picture, in the new size.
                tx = tx * w / oldw
                ty = ty * h / oldh
            }
        }
    }

    // ---------- zoom ----------

    private fun openZoomedOnce() {
        if (area == null || openedZoomed || width <= 0 || height <= 0) return
        openedZoomed = true
        showArea(animate = false)
    }

    private fun toggleZoom() {
        if (zoomed() || shape > 0f) showWhole() else showArea(animate = true)
    }

    /** The zoom area, the box in its shape; asks the screen for room first when the space is too short for it. */
    private fun showArea(animate: Boolean) {
        val zoomArea = area ?: return
        if (!roomWanted && onRoomWanted != null && maxBoxWidth / zoomArea.ratio(pictureRatio) > maxBoxHeight + 1f) {
            roomWanted = true
            afterRoom = { showArea(animate) }
            onRoomWanted?.invoke(true)
            requestLayout()
            return
        }
        if (!animate) {
            animator?.cancel()
            shape = 1f
            atArea = true
            fitAreaOnLayout = true
            requestLayout()
            updateToggle()
            return
        }
        // Where the picture ends: the area in the box of its shape.
        val boxWidth = maxBoxWidth
        val boxHeight = min(maxBoxWidth / zoomArea.ratio(pictureRatio), maxBoxHeight)
        val target = zoomArea.transform(boxWidth, boxWidth / pictureRatio, boxWidth, boxHeight)
        animateTo(target.scale, target.translateX, target.translateY, 1f) {
            atArea = true
            fitAreaOnLayout = true
            requestLayout()
        }
    }

    /** The whole picture, in its own shape; the screen gets its room back. */
    private fun showWhole() {
        atArea = false
        animateTo(1f, 0f, 0f, 0f) { giveBackRoom() }
    }

    private fun giveBackRoom() {
        if (!roomWanted || pictureNeedsRoom) return
        roomWanted = false
        onRoomWanted?.invoke(false)
    }

    /** The picture exactly on the zoom area, in the box as it is now. */
    private fun fitArea() {
        val t = area?.transform(pictureWidth, pictureHeight, width.toFloat(), height.toFloat()) ?: return
        apply(t.scale, t.translateX, t.translateY)
        atArea = true
    }

    private fun animateTo(targetScale: Float, targetX: Float, targetY: Float, targetShape: Float, onEnd: (() -> Unit)? = null) {
        animator?.cancel()
        val fromScale = scale
        val fromX = tx
        val fromY = ty
        val fromShape = shape
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                val newShape = fromShape + (targetShape - fromShape) * f
                if (newShape != shape) {
                    shape = newShape
                    requestLayout()
                }
                apply(fromScale + (targetScale - fromScale) * f, fromX + (targetX - fromX) * f, fromY + (targetY - fromY) * f)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    shape = targetShape
                    requestLayout()
                    onEnd?.invoke()
                    updateToggle()
                }
            })
            start()
        }
    }

    private fun apply(newScale: Float, newX: Float, newY: Float) {
        scale = ZoomArea.clampScale(newScale)
        val boxWidth = if (width > 0) width.toFloat() else pictureWidth
        val boxHeight = if (height > 0) height.toFloat() else pictureHeight
        tx = ZoomArea.clampTranslation(newX, boxWidth, pictureWidth, scale)
        ty = ZoomArea.clampTranslation(newY, boxHeight, pictureHeight, scale)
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

    /** What the corner button shows now (null until set): true = back to the whole picture. */
    private var toggleOut: Boolean? = null

    private fun updateToggle() {
        val out = zoomed() || shape > 0f
        toggle.visibility = if (area != null || out) View.VISIBLE else View.GONE
        if (toggleOut == out) return
        toggleOut = out
        toggle.setImageResource(if (out) R.drawable.ic_zoom_out else R.drawable.ic_zoom_in)
        toggle.contentDescription = Texts.get(if (out) "zoom_whole_picture" else "zoom_in_area")
    }

    // ---------- touch ----------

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
