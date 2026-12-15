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

package org.linhome.utils

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * A door's `zoom_area`: the part of its picture the app can zoom to, as `left,top,width,height` in percent of the
 * picture as the app shows it (`25,10,50,50` = the middle half, starting 10% from the top). With `start_zoomed` the
 * picture opens on it.
 *
 * The site sends it as that text or as a list of four numbers. A rectangle that is too small, or not inside the
 * picture, is cut to fit; one that cannot be read is ignored.
 */
data class ZoomArea(val left: Float, val top: Float, val width: Float, val height: Float) {

    /** Stored form: the four numbers, at most two decimals, no trailing zeros. */
    override fun toString(): String = listOf(left, top, width, height).joinToString(",") { format(it) }

    /**
     * How to show this area in a view of [viewWidth] x [viewHeight]: one scale for both axes (the area whole, the
     * rest of the picture around it where it fits), and the translation of the scaled picture, pivot at its top
     * left, kept so the picture still covers the view.
     */
    fun transform(viewWidth: Float, viewHeight: Float): Transform = transform(viewWidth, viewHeight, viewWidth, viewHeight)

    /**
     * The same in a box of [boxWidth] x [boxHeight] that shows a picture of [pictureWidth] x [pictureHeight] (at scale
     * 1, its top left at the box's): the area as large as fits in the box, centred.
     */
    fun transform(pictureWidth: Float, pictureHeight: Float, boxWidth: Float, boxHeight: Float): Transform {
        val scale = clampScale(min(boxWidth / (width / 100f * pictureWidth), boxHeight / (height / 100f * pictureHeight)))
        val centerX = (left + width / 2f) / 100f * pictureWidth
        val centerY = (top + height / 2f) / 100f * pictureHeight
        return Transform(
            scale,
            clampTranslation(boxWidth / 2f - centerX * scale, boxWidth, pictureWidth, scale),
            clampTranslation(boxHeight / 2f - centerY * scale, boxHeight, pictureHeight, scale)
        )
    }

    /** The shape (width / height) of this area on a picture of shape [pictureRatio]. */
    fun ratio(pictureRatio: Float): Float = pictureRatio * width / height

    /** A scale and translation of the picture (pivot at the view's top left). */
    data class Transform(val scale: Float, val translateX: Float, val translateY: Float)

    companion object {
        const val MAX_SCALE = 6f
        /** The smallest side an area may have, in percent (a larger zoom than [MAX_SCALE] is not useful). */
        private const val MIN_SIDE = 100f / MAX_SCALE

        fun clampScale(scale: Float): Float = scale.coerceIn(1f, MAX_SCALE)

        /** A translation that leaves no gap between the scaled picture and the view's edge. */
        fun clampTranslation(translation: Float, viewSize: Float, scale: Float): Float =
            clampTranslation(translation, viewSize, viewSize, scale)

        /**
         * The same for a picture of [pictureSize] in a box of [boxSize]: no gap at the box's edges while the scaled
         * picture is larger than the box, centred while it is smaller.
         */
        fun clampTranslation(translation: Float, boxSize: Float, pictureSize: Float, scale: Float): Float {
            val scaled = pictureSize * scale
            return if (scaled <= boxSize) (boxSize - scaled) / 2f else translation.coerceIn(boxSize - scaled, 0f)
        }

        /** The area a view shows when its picture is scaled by [scale] and moved by [tx], [ty]. */
        fun visible(viewWidth: Float, viewHeight: Float, scale: Float, tx: Float, ty: Float): ZoomArea? =
            visible(viewWidth, viewHeight, viewWidth, viewHeight, scale, tx, ty)

        /** The same for a picture of [pictureWidth] x [pictureHeight] in a box of [boxWidth] x [boxHeight]. */
        fun visible(pictureWidth: Float, pictureHeight: Float, boxWidth: Float, boxHeight: Float, scale: Float, tx: Float, ty: Float): ZoomArea? {
            if (pictureWidth <= 0f || pictureHeight <= 0f || boxWidth <= 0f || boxHeight <= 0f || scale <= 0f) return null
            val left = max(0f, -tx / scale / pictureWidth * 100f)
            val top = max(0f, -ty / scale / pictureHeight * 100f)
            return ZoomArea(
                round2(left),
                round2(top),
                round2(min(100f - left, boxWidth / scale / pictureWidth * 100f)),
                round2(min(100f - top, boxHeight / scale / pictureHeight * 100f))
            )
        }

        /** Reads the site's value: `"25,10,50,50"`, `[25,10,50,50]` or null. */
        fun parse(value: Any?): ZoomArea? {
            val numbers: List<Float?> = when (value) {
                null, JSONObject.NULL -> return null
                is JSONArray -> (0 until value.length()).map { value.optDouble(it).takeIf { d -> !d.isNaN() }?.toFloat() }
                is Collection<*> -> value.map { (it as? Number)?.toFloat() ?: it?.toString()?.trim()?.toFloatOrNull() }
                else -> value.toString().trim().removePrefix("[").removeSuffix("]").split(',', ';', ' ')
                    .filter { it.isNotBlank() }.map { it.trim().toFloatOrNull() }
            }
            if (numbers.size != 4 || numbers.any { it == null || it.isNaN() || it.isInfinite() }) return null
            val (l, t, w, h) = numbers.map { it!! }
            if (w <= 0f || h <= 0f) return null
            val width = max(min(w, 100f), MIN_SIDE)
            val height = max(min(h, 100f), MIN_SIDE)
            val left = l.coerceIn(0f, 100f - width)
            val top = t.coerceIn(0f, 100f - height)
            return ZoomArea(round2(left), round2(top), round2(width), round2(height))
        }

        /** Reads `start_zoomed`: true, 1, "true", "yes", "1"; anything else is false. */
        fun parseStartZoomed(value: Any?): Boolean = when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> value.trim().lowercase(Locale.ROOT) in setOf("true", "1", "yes", "on")
            else -> false
        }

        private fun round2(value: Float): Float = Math.round(value * 100f) / 100f

        private fun format(value: Float): String =
            String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
    }
}
