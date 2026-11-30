package org.linhome.webhooks

/**
 * What the site said in answer to `who_answered`: [name] took the call elsewhere, or, when [openedDoor], opened the
 * door from Adonis (HA's trincar button, another phone's ring_open) - the site's `opened_by`, which ends the ring
 * with nobody connected, so the call here ended missed rather than answered elsewhere.
 */
data class WhoAnswered(val name: String, val openedDoor: Boolean) {
    companion object {
        /** From the answer's body: `opened_by` first, else `answered_by`; null when neither names anyone. */
        fun parse(body: org.json.JSONObject?): WhoAnswered? {
            if (body == null) return null
            fun field(key: String): String? = if (body.isNull(key)) null else body.optString(key, "").trim().ifEmpty { null }
            field("opened_by")?.let { return WhoAnswered(it, true) }
            return field("answered_by")?.let { WhoAnswered(it, false) }
        }
    }
}
