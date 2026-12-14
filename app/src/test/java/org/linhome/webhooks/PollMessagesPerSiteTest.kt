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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Pushed settings are kept, and notified, one per site: two sites pushing together must not replace each other. */
class PollMessagesPerSiteTest {

    private val laranjeiras1 = "https://montesclaros.example.org:8124/api/public/adonis-open/claim/aaa"
    private val laranjeiras2 = "https://montesclaros.example.org:8124/api/public/adonis-open/claim/bbb"
    private val azinhaga = "https://lumiar.example.org:8124/api/public/adonis-open/claim/ccc"

    @Test
    fun anotherSitesPushIsKept() {
        assertEquals(setOf(laranjeiras1, azinhaga), PollMessages.withPush(setOf(laranjeiras1), azinhaga))
    }

    @Test
    fun aSitesNewerPushReplacesItsOlderOne() {
        assertEquals(setOf(laranjeiras2, azinhaga), PollMessages.withPush(setOf(laranjeiras1, azinhaga), laranjeiras2))
    }

    @Test
    fun eachSiteHasItsOwnNotificationAndKeepsIt() {
        val a = PollMessages.notificationIdFor("montesclaros.example.org")
        val b = PollMessages.notificationIdFor("lumiar.example.org")
        assertNotEquals(a, b)
        assertEquals(a, PollMessages.notificationIdFor("MontesClaros.example.org"))
        assertNotEquals(7342, a)
    }
}
