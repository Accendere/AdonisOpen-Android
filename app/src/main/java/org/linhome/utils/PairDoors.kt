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

import org.linhome.entities.Action
import org.linhome.sites.SiteRegistry

/**
 * Pair doors: two doors (SIP doors, or a SIP door and a camera door) linked so one button switches from one to the
 * other. A door stores its pair as the other door's address; the link works both ways, so a door with no pair of its
 * own is paired with any door that names it.
 *
 * The switch button (type [SWITCH_TYPE]) only switches: hang up, then call the pair door (or open its live view). No
 * DTMF, no webhook. A door whose pair has a switch button gets one too (the switch-back), see [buttons].
 */
object PairDoors {

    /** The app's action type of the switch button (a section of the theme's action_types.xml). */
    const val SWITCH_TYPE = "action_switch_door"

    /** The code a switch button carries (the site sends `pair`; nothing is ever sent with it). */
    const val SWITCH_CODE = "pair"

    fun isSwitch(action: Action): Boolean = action.type == SWITCH_TYPE

    /** What two door addresses are compared by: `user@host` in lower case, or a camera's `camera:<id>`. */
    fun key(address: String?): String? = SiteRegistry.doorKey(address)

    /** True when [a] and [b] are the same door's address (scheme, case, port and parameters aside). */
    fun sameAddress(a: String?, b: String?): Boolean {
        val keyA = key(a) ?: return false
        return keyA == key(b)
    }

    /**
     * [door]'s pair among [doors]: the door its own pair address names, else a door whose pair address names [door].
     * Never [door] itself. Null when it has none (or the door it names is not on the phone).
     */
    fun <T> pairOf(door: T, doors: List<T>, address: (T) -> String?, pair: (T) -> String?): T? {
        val own = key(address(door)) ?: return null
        val others = doors.filter { it !== door && key(address(it)) != own }
        pair(door)?.let { named -> others.firstOrNull { sameAddress(address(it), named) }?.let { return it } }
        return others.firstOrNull { sameAddress(pair(it), address(door)) }
    }

    /**
     * The buttons a call or camera screen shows for a door, from its [own]:
     * - without a pair, no switch button (it would have nowhere to go);
     * - with a pair, its own as they are when one is a switch button, or when the pair has none;
     * - else (the pair has a switch button, this door none) a switch button added last: the switch-back. When the
     *   screen shows at most [limit] buttons, it takes the last place rather than being cut.
     */
    fun buttons(own: List<Action>, hasPair: Boolean, pairHasSwitch: Boolean, limit: Int = Int.MAX_VALUE): List<Action> {
        if (!hasPair) return own.filterNot(::isSwitch)
        if (own.any(::isSwitch) || !pairHasSwitch) return own
        val kept = if (limit > 0 && own.size >= limit) own.take(limit - 1) else own
        return kept + Action(SWITCH_TYPE, SWITCH_CODE)
    }
}
