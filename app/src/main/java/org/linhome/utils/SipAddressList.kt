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

/**
 * A door's alternative SIP addresses: one text value holding a comma-separated list of SIP URIs,
 * `"sip:402@10.0.10.121, sip:lumiar.azinhaga@sip.linhome.org"`. A list of one is a single plain URI,
 * so doors stored before lists existed need no migration.
 *
 * The separator is a comma because `;` starts SIP URI parameters, and SIP headers put `,` between
 * addresses. Whitespace around each entry is ignored. A vCard may escape the comma as `\,`: that
 * counts as a separator too.
 */
object SipAddressList {

    const val SEPARATOR = ", "

    /** The entries of [raw], trimmed, blanks dropped. Null or blank gives an empty list. */
    fun split(raw: String?): List<String> =
        raw?.replace("\\,", ",")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    /** The stored form of [entries]: joined with [SEPARATOR], null when there are none. */
    fun join(entries: List<String>): String? =
        entries.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(SEPARATOR).ifEmpty { null }

    /** `sip:` in front of [entry] unless it already has `sip:` or `sips:`. */
    fun withScheme(entry: String): String {
        val trimmed = entry.trim()
        return if (trimmed.startsWith("sip:", ignoreCase = true) || trimmed.startsWith("sips:", ignoreCase = true)) trimmed
        else "sip:$trimmed"
    }

    /**
     * Each entry of [raw] passed through [format] (by default: add `sip:` when missing), duplicates
     * dropped, rejoined. Null when the list is empty.
     */
    fun normalize(raw: String?, format: (String) -> String = ::withScheme): String? {
        val seen = HashSet<String>()
        return join(split(raw).map(format).filter { seen.add(key(it)) })
    }

    /** What two entries are compared by: no scheme, no surrounding spaces, any case. */
    fun key(entry: String): String =
        entry.trim().lowercase().removePrefix("sips:").removePrefix("sip:")

    /** True when [a] and [b] hold the same entries, whatever their order, spacing or case. */
    fun sameEntries(a: String?, b: String?): Boolean =
        split(a).map(::key).toSet() == split(b).map(::key).toSet()

    /** True when [entry] is one of the entries of [raw]. */
    fun contains(raw: String?, entry: String): Boolean = split(raw).any { key(it) == key(entry) }

    /**
     * True when one entry of [raw] has the caller's user and domain. [parse] turns an entry into its
     * user and domain (the app uses Linphone's own address parser, as for a door's main address).
     */
    fun matches(raw: String?, user: String?, domain: String?, parse: (String) -> Pair<String?, String?>?): Boolean =
        split(raw).any { entry ->
            parse(entry)?.let { (entryUser, entryDomain) -> entryUser == user && entryDomain == domain } == true
        }

    /** The first entry of [raw] that doesn't match [pattern], or null when they all do. */
    fun firstInvalid(raw: String?, pattern: Regex): String? = split(raw).firstOrNull { !pattern.matches(it) }

    /**
     * A door read back from its contact card: the main address and the alternative list.
     * [sipAddresses] are the card's SIP addresses in card order (the main one first, then one per
     * alternative); [extendedAlternatives] are the values of the card's alternative-address property.
     * The property holds the whole list and wins; cards without it keep the old fallback (every SIP
     * address after the first). The main address is the first SIP address that isn't an alternative, so
     * an entry is never taken for it.
     */
    fun fromCard(sipAddresses: List<String>, extendedAlternatives: List<String>?): Pair<String?, String?> {
        val fromProperty = extendedAlternatives?.flatMap { split(it) }.orEmpty()
        val alternatives = if (fromProperty.isNotEmpty()) join(fromProperty) else join(sipAddresses.drop(1))
        val main = sipAddresses.firstOrNull { !contains(alternatives, it) } ?: sipAddresses.firstOrNull()
        return main to alternatives
    }
}
