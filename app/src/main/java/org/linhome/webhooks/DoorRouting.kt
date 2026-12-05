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
package org.linhome.webhooks

import org.json.JSONArray
import org.json.JSONObject

/** One place a door's calls can go: an extension [target] with its [label] and mdi [icon] (no `mdi:` prefix). */
data class RoutingOption(val target: String, val label: String, val icon: String?)

/**
 * Where one door rings, as the site's `routing` / `routing_set` answer says (Adonis
 * `docs/features/adonis-open-webhooks.md`, section 6c). [door] is the door's name on the phone; [current] null is
 * nowhere ("only the phones"). Plain Kotlin, unit tested.
 */
data class DoorRouting(
    val door: String,
    val source: String?,
    val resolver: String?,
    val title: String,
    val current: String?,
    val currentLabel: String?,
    val currentIcon: String?,
    val default: String?,
    val allowNone: Boolean,
    val noneLabel: String?,
    val noneIcon: String?,
    val options: List<RoutingOption>,
    val haPath: String?,
    /** The other people whose app the door calls too (`also_ringing`), as planned; empty when none or an older site. */
    val alsoRinging: List<String> = emptyList()
) {
    /** The first [max] of [alsoRinging], then "+N" for the rest ("Ana, Rui, ts +2"); null when there is nobody. */
    fun alsoShort(max: Int = ALSO_SHOWN): String? = shortList(alsoRinging, max)

    /**
     * For a ringing call: where the door is routed besides this phone, the current target's label first (left out when
     * it rings nowhere, "only the phones") and then [alsoRinging], shortened like [alsoShort]; null when neither.
     */
    fun routedAlso(max: Int = ALSO_SHOWN): String? =
        shortList(listOfNotNull(if (current == null) null else label("")).filter { it.isNotBlank() } + alsoRinging, max)

    private fun shortList(names: List<String>, max: Int): String? {
        if (names.isEmpty()) return null
        val shown = names.take(max).joinToString(", ")
        val more = names.size - max
        return if (more > 0) "$shown +$more" else shown
    }

    /** What the line under the door says: nowhere's label (or [noneFallback]), the option's, else the target itself. */
    fun label(noneFallback: String): String = labelOf(current, currentLabel, noneFallback)

    /** The label of [target] (null = nowhere) as this door's options name it. */
    fun labelOf(target: String?, given: String? = null, noneFallback: String): String {
        if (target == null) return noneLabel ?: noneFallback
        return given ?: options.firstOrNull { it.target == target }?.label ?: target
    }

    /** The mdi icon of where it rings now, or null (an unlisted target has none). */
    val icon: String?
        get() = if (current == null) noneIcon else currentIcon ?: options.firstOrNull { it.target == current }?.icon

    /** The sheet's title: the site's, or [fallback] when it gave `""`. */
    fun titleOr(fallback: String): String = title.ifBlank { fallback }

    /** Rings at [target] now (a `routing_changed` hint): its label from the message, else from the options. */
    fun withCurrent(target: String?, label: String?): DoorRouting {
        val option = target?.let { t -> options.firstOrNull { it.target == t } }
        return copy(
            current = target,
            currentLabel = if (target == null) noneLabel else label ?: option?.label ?: target,
            currentIcon = if (target == null) noneIcon else option?.icon
        )
    }

    companion object {
        /** How many names [alsoShort] shows before "+N". */
        const val ALSO_SHOWN = 3

        /** One `doors` entry; null when it names no door. */
        fun parse(json: JSONObject?): DoorRouting? {
            json ?: return null
            val door = json.string("door") ?: return null
            val options = json.optJSONArray("options")?.let { array ->
                (0 until array.length()).mapNotNull { i ->
                    val option = array.optJSONObject(i) ?: return@mapNotNull null
                    val target = option.string("target") ?: return@mapNotNull null
                    RoutingOption(target, option.string("label") ?: target, option.string("icon"))
                }
            } ?: emptyList()
            return DoorRouting(
                door = door,
                source = json.string("source"),
                resolver = json.string("resolver"),
                title = json.string("title") ?: "",
                current = json.string("current"),
                currentLabel = json.string("current_label"),
                currentIcon = json.string("current_icon"),
                default = json.string("default"),
                allowNone = json.opt("allow_none") == true,
                noneLabel = json.string("none_label"),
                noneIcon = json.string("none_icon"),
                options = options,
                haPath = json.string("ha_path")?.takeIf { it.startsWith("/") },
                alsoRinging = json.optJSONArray("also_ringing")?.let { array ->
                    (0 until array.length()).mapNotNull { i -> array.optString(i).trim().ifEmpty { null } }.distinct()
                } ?: emptyList()
            )
        }

        /** The `routing` answer's `doors`; null when the answer has no `doors` list (not a routing answer). */
        fun parseDoors(body: JSONObject?): List<DoorRouting>? {
            val array: JSONArray = body?.optJSONArray("doors") ?: return null
            return (0 until array.length()).mapNotNull { parse(array.optJSONObject(it)) }
        }

        /** A JSON string field, trimmed; null when missing, null or empty. Numbers (an extension sent as 250) count. */
        internal fun JSONObject.string(key: String): String? {
            if (!has(key) || isNull(key)) return null
            return when (val value = opt(key)) {
                is String -> value.trim().ifEmpty { null }
                is Number -> value.toString()
                else -> null
            }
        }
    }
}

/** What asking `routing` gave. */
sealed class RoutingFetch {
    /** The site answered: [doors] of this person that have a routing choice (may be empty). */
    data class Doors(val doors: List<DoorRouting>) : RoutingFetch()

    /** The site has no `routing` (404, an older Adonis) or is in its back-off: hide routing for it. */
    object Unsupported : RoutingFetch()

    /** No answer, not now (network, timeout, no connection): keep what was shown. */
    object Failed : RoutingFetch()
}

/** What `routing_set` gave. */
sealed class RoutingSetResult {
    /** Changed: [routing] is the door as the site reads it back (null if the answer didn't carry it). */
    data class Done(val routing: DoorRouting?) : RoutingSetResult()

    /** Not changed: [message] is the site's reason to show (null: none given, or no answer). */
    data class Failed(val message: String?) : RoutingSetResult()
}

/** The app's icon (`icons/<name>` in the theme) for a site's mdi icon name, with a generic fallback. */
object RoutingIcons {
    const val FALLBACK = "icons/bell"
    const val NONE = "icons/bell_off"

    fun themeIcon(mdi: String?): String {
        val name = mdi?.trim()?.lowercase()?.removePrefix("mdi:")?.ifEmpty { null } ?: return FALLBACK
        return when {
            name.startsWith("bell-off") || name.startsWith("bell-cancel") || name.startsWith("phone-off") ||
                name.startsWith("volume-off") || name == "cancel" || name == "close-circle" -> NONE
            name.startsWith("home") || name.startsWith("house") -> "icons/home"
            name.startsWith("cellphone") || name.startsWith("tablet") || name.startsWith("phone-android") -> "icons/cellphone"
            name.startsWith("account") -> "icons/account"
            name.startsWith("phone") || name.startsWith("deskphone") -> "icons/phone"
            name.startsWith("door") -> "icons/door"
            name.startsWith("gate") -> "icons/gate"
            name.startsWith("garage") -> "icons/garage"
            name.startsWith("speaker") || name.startsWith("volume") -> "icons/speaker"
            else -> FALLBACK
        }
    }
}
