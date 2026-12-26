package org.linhome.webhooks

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ConfigRequestTest {
    private val claim = "https://house.example/api/public/adonis-open/claim/" + "a".repeat(43)

    private fun answer(url: String) = JSONObject().put("success", true).put("claim_url", url)

    @Test
    fun aClaimOnTheSitesOwnHostIsTaken() {
        assertEquals(ConfigRequest.Link(claim), ConfigRequest.parse(answer(claim), "house.example"))
    }

    @Test
    fun aClaimElsewhereOrNoneIsAFailure() {
        assertEquals(ConfigRequest.Failed, ConfigRequest.parse(answer(claim), "other.example"))
        assertEquals(ConfigRequest.Failed, ConfigRequest.parse(answer(claim), null))
        assertEquals(ConfigRequest.Failed, ConfigRequest.parse(answer(claim.replace("https", "http")), "house.example"))
        assertEquals(ConfigRequest.Failed, ConfigRequest.parse(JSONObject(), "house.example"))
        assertEquals(ConfigRequest.Failed, ConfigRequest.parse(null, "house.example"))
    }
}
