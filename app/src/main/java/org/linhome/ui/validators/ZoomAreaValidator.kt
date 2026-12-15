/*
 * Copyright (c) 2026 Adonis Open Contributors.
 *
 * This file is part of Adonis Open (fork of linhome-android,
 * see https://www.linhome.org).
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

package org.linhome.ui.validators

import org.linhome.utils.ZoomArea

/** An optional door zoom area: empty, or the four numbers `left,top,width,height` that [ZoomArea.parse] reads. */
class ZoomAreaValidator : GenericStringValidator("invalid_zoom_area") {
    override fun validity(s: CharSequence): Pair<Boolean, String?> =
        if (s.isBlank() || ZoomArea.parse(s.toString()) != null) Pair(true, null) else Pair(false, errorText)
}
