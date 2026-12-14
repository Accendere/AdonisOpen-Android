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

package org.linhome.ui.validators

import org.linhome.customisation.Texts
import org.linhome.utils.SipAddressList

/**
 * An optional comma-separated list of SIP addresses (a door's alternative addresses). Each entry
 * must be `[sip:|sips:]user@domain`; the error names the first entry that isn't.
 */
class SipAddressListValidator : GenericStringValidator("invalid_sip_uri") {
    override fun validity(s: CharSequence): Pair<Boolean, String?> {
        val wrong = SipAddressList.firstInvalid(s.toString(), ENTRY) ?: return Pair(true, null)
        return Pair(false, Texts.get("invalid_sip_uri_entry", wrong))
    }

    companion object {
        val ENTRY = Regex("^(?:sips?:)?[^@\\s,]+@[^@\\s,]+$", RegexOption.IGNORE_CASE)
    }
}
