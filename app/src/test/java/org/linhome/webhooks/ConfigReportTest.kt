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

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linhome.utils.AdonisDeviceConfig
import org.linhome.utils.AdonisSipConfig
import org.linhome.utils.DeviceImport
import org.linhome.utils.ImportChange
import org.linhome.utils.ImportPlan
import org.linhome.utils.ImportSelection
import org.linhome.utils.SipImport
import org.linhome.utils.WebhookImport

class ConfigReportTest {

    @Test
    fun secretHashIsShortStableAndTellsValuesApart() {
        val hash = ConfigReport.secretHash("s3cret")
        assertTrue(hash.matches(Regex("sha256:[0-9a-f]{16}")))
        assertEquals(hash, ConfigReport.secretHash("s3cret"))
        assertTrue(hash != ConfigReport.secretHash("s3cret2"))
        // The first 16 hex digits of SHA-256("abc"), so the site's PHP computes the same.
        assertEquals("sha256:ba7816bf8f01cfea", ConfigReport.secretHash("abc"))
    }

    @Test
    fun theSetupIsSentWithItsSecretsHashedAndEverythingElseAsItCame() {
        val setup = """{"sip":{"username":"pgr","password":"pw","domain":"sip.linhome.org"},
            "devices":[{"name":"Porta","address":"alameda.porta"}],
            "webhook_baseurl":"https://alameda.example/api/public/webhooks/adonis-open","webhook_user":"pgr","webhook_token":"tok",
            "site_id":"alameda_hass"}"""
        val sanitized = ConfigReport.sanitizedSetup(setup)!!
        val text = sanitized.toString()
        assertFalse(text.contains("\"pw\""))
        assertFalse(text.contains("\"tok\""))
        assertEquals(ConfigReport.secretHash("pw"), sanitized.getJSONObject("sip").getString("password"))
        assertEquals(ConfigReport.secretHash("tok"), sanitized.getString("webhook_token"))
        assertEquals("alameda.porta", sanitized.getJSONArray("devices").getJSONObject(0).getString("address"))
        assertEquals("alameda_hass", sanitized.getString("site_id"))
    }

    @Test
    fun aFlatSetupHasItsPasswordHashedToo() {
        val sanitized = ConfigReport.sanitizedSetup("""{"username":"pgr","pass":"pw","domain":"d"}""")!!
        assertEquals(ConfigReport.secretHash("pw"), sanitized.getString("pass"))
    }

    @Test
    fun notJsonIsNoSetup() {
        assertNull(ConfigReport.sanitizedSetup("adonis://configure?user=x"))
        assertNull(ConfigReport.sanitizedSetup(null))
    }

    private val sip = AdonisSipConfig("pgr", "pw", "sip.linhome.org")
    private val porta = AdonisDeviceConfig("Porta", "alameda.porta")
    private val garagem = AdonisDeviceConfig("Garagem", "alameda.garagem")

    private fun plan(sip: ImportChange, porta: ImportChange, garagem: ImportChange, webhook: ImportChange) = ImportPlan(
        sip = SipImport(this.sip, sip, emptyList(), null),
        devices = listOf(DeviceImport(0, this.porta, porta, emptyList(), null), DeviceImport(1, this.garagem, garagem, emptyList(), null)),
        webhook = WebhookImport(null, webhook, emptyList())
    )

    @Test
    fun skippedListsWhatWouldHaveChangedAndWasLeftOut() {
        val plan = plan(ImportChange.CHANGED, ImportChange.CHANGED, ImportChange.NEW, ImportChange.CHANGED)
        val skipped = ConfigReport.skipped(plan, ImportSelection(sip = false, devices = setOf(0), webhook = true))
        assertTrue(skipped.getBoolean("sip"))
        assertFalse(skipped.getBoolean("webhook"))
        assertEquals(listOf("alameda.garagem"), (0 until skipped.getJSONArray("doors").length()).map { skipped.getJSONArray("doors").getString(it) })
    }

    @Test
    fun whatWasAlreadyTheSameIsNotLeftOut() {
        // The import screen leaves unchanged parts unticked: nothing was left out by the person.
        val plan = plan(ImportChange.UNCHANGED, ImportChange.CHANGED, ImportChange.UNCHANGED, ImportChange.UNCHANGED)
        val skipped = ConfigReport.skipped(plan, ImportSelection(sip = false, devices = setOf(0), webhook = false))
        assertFalse(skipped.getBoolean("sip"))
        assertFalse(skipped.getBoolean("webhook"))
        assertEquals(0, skipped.getJSONArray("doors").length())
    }

    @Test
    fun aSetupAppliedWithoutTheScreenSkippedNothing() {
        val skipped = ConfigReport.skipped(null, null)
        assertFalse(skipped.getBoolean("sip"))
        assertEquals(0, skipped.getJSONArray("doors").length())
    }

    @Test
    fun localChangesAreWhatImportingTheSetupAgainWouldChange() {
        val plan = ImportPlan(
            sip = SipImport(sip, ImportChange.UNCHANGED, emptyList(), null),
            devices = listOf(
                DeviceImport(0, porta, ImportChange.CHANGED, listOf("name"), "A minha porta"),
                DeviceImport(1, garagem, ImportChange.NEW, emptyList(), null),
                DeviceImport(2, AdonisDeviceConfig("Pátio", "camera:patio"), ImportChange.UNCHANGED, emptyList(), "Pátio")
            ),
            webhook = WebhookImport(null, ImportChange.CHANGED, listOf("events"), replacesLocalEdits = true)
        )
        val changes = ConfigReport.localChanges(plan)
        assertEquals(3, changes.length())
        val door = changes.getJSONObject(0)
        assertEquals("door", door.getString("part"))
        assertEquals("changed", door.getString("change"))
        assertEquals("alameda.porta", door.getString("address"))
        assertEquals("name", door.getJSONArray("differences").getString(0))
        assertEquals("new", changes.getJSONObject(1).getString("change"))
        val webhook = changes.getJSONObject(2)
        assertEquals("webhook", webhook.getString("part"))
        assertTrue(webhook.getBoolean("edited_locally"))
    }

    @Test
    fun aDoorWhoseButtonsDifferNamesThemOnBothSides() {
        val plan = ImportPlan(
            sip = null,
            devices = listOf(DeviceImport(0, porta, ImportChange.CHANGED, listOf("actions"), "Porta",
                actionsNow = listOf("action_open_door~7*"), actionsSetup = listOf("action_open_door~7*", "action_open_garage~garage~site"))),
            webhook = null
        )
        val door = ConfigReport.localChanges(plan).getJSONObject(0)
        assertEquals("action_open_door~7*", door.getJSONArray("actions_phone").getString(0))
        assertEquals(2, door.getJSONArray("actions_setup").length())
        assertFalse(ConfigReport.localChanges(ImportPlan(null, listOf(DeviceImport(0, porta, ImportChange.CHANGED, listOf("name"), "Porta")), null)).getJSONObject(0).has("actions_phone"))
    }

    @Test
    fun theBodyCarriesEveryPartAndNoToken() {
        val config = WebhookConfig("https://site.example/hooks", "pgr", "tok", pollMode = PollMode.FOREGROUND_ONLY, events = setOf("poll_foreground", "door_action"))
        val app = ConfigReport.appSettings(ConfigReport.AppSettings(true, false, true, 15, true, false, true, false, true, listOf("Porta B", "Porta A")))
        val body = ConfigReport.body(ConfigReport.REASON_DAILY, null, org.json.JSONArray(), ConfigReport.webhook(config), app)
        assertEquals("daily", body.getString("reason"))
        assertTrue(body.isNull("received"))
        assertEquals("foreground_only", body.getJSONObject("webhook").getString("poll_mode"))
        assertFalse(body.toString().contains("tok\""))
        assertEquals(15, body.getJSONObject("app").getJSONObject("auto_close").getInt("seconds"))
        assertFalse(body.getJSONObject("app").getBoolean("site_calls_enabled"))
        assertTrue(body.getJSONObject("app").getBoolean("auto_apply_settings"))
        assertEquals("Porta A", body.getJSONObject("app").getJSONArray("disabled_doors").getString(0))
        assertTrue(JSONObject(body.toString()).has("local_changes"))
    }
}
