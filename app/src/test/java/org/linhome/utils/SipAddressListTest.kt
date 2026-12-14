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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linhome.ui.validators.SipAddressListValidator

class SipAddressListTest {

    /** Stand-in for Linphone's address parser: user and domain of `[sip:]user@domain[;params]`. */
    private val parse: (String) -> Pair<String?, String?>? = { entry ->
        val bare = entry.trim().removePrefix("sips:").removePrefix("sip:").substringBefore(';')
        if ('@' in bare) bare.substringBefore('@') to bare.substringAfter('@') else null
    }

    @Test
    fun aCallerMatchingTheSecondEntryIsRecognised() {
        val list = "sip:lumiar.azinhaga@sip.linhome.org, sip:402@10.0.10.121"
        assertTrue(SipAddressList.matches(list, "402", "10.0.10.121", parse))
        assertTrue(SipAddressList.matches(list, "lumiar.azinhaga", "sip.linhome.org", parse))
        assertFalse(SipAddressList.matches(list, "402", "10.0.10.10", parse))
    }

    @Test
    fun aSingleAddressMatchesAsBefore() {
        assertTrue(SipAddressList.matches("sip:402@10.0.10.121", "402", "10.0.10.121", parse))
        assertFalse(SipAddressList.matches(null, "402", "10.0.10.121", parse))
        assertFalse(SipAddressList.matches("", "402", "10.0.10.121", parse))
    }

    @Test
    fun normalisingAddsTheSchemeAndTidiesTheSpacing() {
        assertEquals(
            "sip:402@10.0.10.121, sip:9402@10.0.10.10, sips:door@sip.example",
            SipAddressList.normalize("  402@10.0.10.121 ,sip:9402@10.0.10.10,, sips:door@sip.example ")
        )
        assertEquals("sip:402@10.0.10.121", SipAddressList.normalize("402@10.0.10.121"))
        assertNull(SipAddressList.normalize(" , "))
        assertNull(SipAddressList.normalize(null))
    }

    @Test
    fun provisioningFormatsEachEntryLikeASingleAddress() {
        assertEquals(
            "sip:402@10.0.10.121, sip:9402@sip.example",
            AdonisProvisioner.formatAlternativeAddresses("sip:402@10.0.10.121 ,9402", "sip.example")
        )
        assertEquals("sip:402@10.0.10.121", AdonisProvisioner.formatAlternativeAddresses(" 402@10.0.10.121 ", "sip.example"))
        assertNull(AdonisProvisioner.formatAlternativeAddresses("", "sip.example"))
    }

    @Test
    fun duplicatesAreDroppedWhenNormalising() {
        assertEquals("sip:402@10.0.10.121", SipAddressList.normalize("sip:402@10.0.10.121, 402@10.0.10.121"))
    }

    @Test
    fun aListSurvivesAContactCardRoundTrip() {
        val main = "sip:lumiar.azinhaga@sip.linhome.org"
        val list = "sip:402@10.0.10.121, sip:9402@10.0.10.10"
        // What Device.friend writes: the main address, one SIP address per entry, the list as a property.
        val sipAddresses = listOf(main) + SipAddressList.split(list)
        assertEquals(main to list, SipAddressList.fromCard(sipAddresses, listOf(list)))
        // A vCard writer that escapes the comma, or one that splits the property into values.
        assertEquals(main to list, SipAddressList.fromCard(sipAddresses, listOf(list.replace(",", "\\,"))))
        assertEquals(main to list, SipAddressList.fromCard(sipAddresses, SipAddressList.split(list)))
    }

    @Test
    fun readingACardNeverTakesAnEntryForTheMainAddress() {
        val main = "sip:door@sip.example"
        val list = "sip:402@10.0.10.121, sip:9402@10.0.10.10"
        // Even if the card hands its SIP addresses back in another order.
        val shuffled = listOf("sip:9402@10.0.10.10", main, "sip:402@10.0.10.121")
        assertEquals(main to list, SipAddressList.fromCard(shuffled, listOf(list)))
    }

    @Test
    fun oldCardsReadAsBefore() {
        // One alternative in the property (cards written before lists).
        assertEquals("sip:a@x" to "sip:b@y", SipAddressList.fromCard(listOf("sip:a@x", "sip:b@y"), listOf("sip:b@y")))
        // No property: the second SIP address is the alternative.
        assertEquals("sip:a@x" to "sip:b@y", SipAddressList.fromCard(listOf("sip:a@x", "sip:b@y"), null))
        // No alternative at all.
        assertEquals("sip:a@x" to null, SipAddressList.fromCard(listOf("sip:a@x"), null))
    }

    @Test
    fun theComparisonIgnoresOrderSpacingAndScheme() {
        assertTrue(SipAddressList.sameEntries("sip:402@10.0.10.121, sip:9402@10.0.10.10", " 9402@10.0.10.10,sip:402@10.0.10.121"))
        assertFalse(SipAddressList.sameEntries("sip:402@10.0.10.121", "sip:402@10.0.10.121, sip:9402@10.0.10.10"))
        assertTrue(SipAddressList.sameEntries(null, " "))
    }

    @Test
    fun theFirstWrongEntryIsNamed() {
        val entry = SipAddressListValidator.ENTRY
        assertNull(SipAddressList.firstInvalid("sip:402@10.0.10.121, 9402@10.0.10.10", entry))
        assertEquals("9402", SipAddressList.firstInvalid("sip:402@10.0.10.121, 9402, foo", entry))
        assertEquals("sip:a b@x", SipAddressList.firstInvalid("sip:a b@x", entry))
        assertNull(SipAddressList.firstInvalid("", entry))
    }
}
