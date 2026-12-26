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
import org.linhome.claim.ClaimContract
import java.net.URI

/** What a site answered to `config_request`. */
sealed class ConfigRequest {
    data class Link(val claimUrl: String) : ConfigRequest() {
        override fun toString() = "Link(host=${ClaimContract.hostOf(claimUrl)})"
    }

    /** The site has no `config_request` (an older Adonis). */
    object Unsupported : ConfigRequest()

    object Failed : ConfigRequest()

    companion object {
        /** The answer's `claim_url`: https, and on [webhookHost] only. */
        fun parse(body: JSONObject?, webhookHost: String?): ConfigRequest {
            val url = ClaimContract.validate(body?.optString("claim_url", "") ?: "") ?: return Failed
            val host = runCatching { URI(url).host?.lowercase() }.getOrNull()
            return if (webhookHost != null && host == webhookHost) Link(url) else Failed
        }
    }
}
