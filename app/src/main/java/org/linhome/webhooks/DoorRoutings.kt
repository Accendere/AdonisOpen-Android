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

import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.linhome.entities.Device
import java.util.Locale

/**
 * The last `routing` answer of each site, in memory: site id -> door name (as the site spells it, matched ignoring
 * case) -> where it rings. Plain Kotlin, unit tested; [DoorRoutings] wires it to the sites and the screens.
 */
class RoutingCache {
    private val sites = HashMap<String, Map<String, DoorRouting>>()

    private fun key(door: String) = door.trim().lowercase(Locale.ROOT)

    /** [siteId] answered: these are its doors with a routing choice now (the others are gone). */
    fun put(siteId: String, doors: List<DoorRouting>) {
        sites[siteId] = doors.associateBy { key(it.door) }
    }

    /** [siteId] has no routing (404, removed): nothing of it shows. */
    fun clear(siteId: String) {
        sites.remove(siteId)
    }

    fun get(siteId: String, door: String?): DoorRouting? = door?.let { sites[siteId]?.get(key(it)) }

    /** One door as `routing_set` read it back. */
    fun replace(siteId: String, routing: DoorRouting) {
        sites[siteId] = (sites[siteId] ?: emptyMap()) + (key(routing.door) to routing)
    }

    /** A `routing_changed` hint: true when a known door now shows something else. Unknown doors wait for the refetch. */
    fun hint(siteId: String, door: String, current: String?, label: String?): Boolean {
        val before = get(siteId, door) ?: return false
        val after = before.withCurrent(current, label)
        if (after == before) return false
        replace(siteId, after)
        return true
    }
}

/**
 * Where the doors ring, for the Doors screen's "Rings at" line: asked of every site when the screen resumes and of
 * one site when its poll says `routing_changed`. Every request runs on the IO dispatcher (see [WebhookEngine]); this
 * object is used from the main thread only.
 */
object DoorRoutings {
    private val cache = RoutingCache()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val jobs = HashMap<String, Job>()
    private var version = 0

    /** Changes whenever a shown routing may have changed: the Doors list redraws. */
    val changed = MutableLiveData(0)

    private fun notifyChanged() {
        changed.value = ++version
    }

    /** Asks every site again (the Doors screen came on). */
    fun refreshAll() = Webhooks.siteList().forEach { refresh(it.id) }

    /** Asks [siteId] again; a request still running for it is replaced. */
    fun refresh(siteId: String) {
        jobs[siteId]?.cancel()
        jobs[siteId] = scope.launch {
            when (val fetched = Webhooks.routing(siteId)) {
                is RoutingFetch.Doors -> cache.put(siteId, fetched.doors)
                RoutingFetch.Unsupported -> cache.clear(siteId)
                RoutingFetch.Failed -> return@launch
            }
            notifyChanged()
        }
    }

    /** The routing of [device]'s door, with its site id; null when its site gives none for it. */
    fun forDevice(device: Device): Pair<String, DoorRouting>? {
        if (device.isCamera()) return null // a camera door rings nowhere
        val site = Webhooks.siteForDoor(device.address) ?: return null
        return cache.get(site.id, device.name)?.let { site.id to it }
    }

    /** The id of the site [device]'s door belongs to; null when no site has it. */
    fun siteOf(device: Device): String? = Webhooks.siteForDoor(device.address)?.id

    /** What is known of [siteId]'s [door] now. */
    fun get(siteId: String, door: String): DoorRouting? = cache.get(siteId, door)

    /** `routing_changed` from [siteId]'s poll: shows the hint at once, then asks the site for the full answer. */
    fun onRoutingChanged(siteId: String, door: String, current: String?, label: String?) {
        if (cache.hint(siteId, door, current, label)) notifyChanged()
        refresh(siteId)
    }

    /** Changes where [siteId]'s [door] rings; on success the line shows the site's read-back at once. */
    suspend fun set(siteId: String, door: String, target: String?): RoutingSetResult {
        val result = Webhooks.routingSet(siteId, door, target)
        if (result is RoutingSetResult.Done) {
            if (result.routing != null) {
                cache.replace(siteId, result.routing)
                notifyChanged()
            } else {
                refresh(siteId)
            }
        }
        return result
    }
}
