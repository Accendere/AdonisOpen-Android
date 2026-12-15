package org.linhome.sites

import org.junit.Assert.assertEquals
import org.junit.Test

/** What a site is called on screen when its link sent no `site_name`: never its raw key (`alameda_hass`). */
class SiteDisplayNameTest {

    @Test
    fun theSiteNameWins() {
        assertEquals("Condomínio da Alameda", Site(1, "alameda_hass", " Condomínio da Alameda ").displayName)
    }

    @Test
    fun aHostKeyLosesItsHostSuffix() {
        assertEquals("Alameda", Site(1, "alameda_hass", null).displayName)
        assertEquals("300", Site(1, "300_hass", "").displayName)
        assertEquals("Montes Claros", Site(1, "montes_claros_hass", null).displayName)
        assertEquals("Dafundo", Site(1, "dafundo-windows", null).displayName)
    }

    @Test
    fun aServerKeyShowsItsHostsFirstLabel() {
        assertEquals("Vega", Site(1, "vega.webredirect.org:8124", null).displayName)
        assertEquals("10.0.0.15", Site(1, "10.0.0.15:8124", null).displayName)
    }
}
