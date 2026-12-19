package app.caro.core

import app.caro.core.geo.LatLng
import app.caro.core.geo.MeasuredLine
import app.caro.core.places.PoiCategory
import app.caro.core.places.Pois
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PoiTests {
    private val file = """
        fuel	petronas	Petronas A	3.01000	101.60100
        fuel	shell	Shell B	3.05000	101.59900
        fuel	petron	Petron Behind	2.99000	101.60000
        fuel		Far Away	3.03000	101.70000
        coffee	zus	ZUS Coffee	3.02000	101.60050
        food	xnasikerabukakyah	Nasi Kerabu Kak Yah Kota Bharu	6.10000	102.20000	Nasi Kerabu Kak Yah
        broken line
    """.trimIndent()
    private val pois = Pois.parse(file)
    // Straight road heading north along lon 101.6, from lat 3.00 to 3.10 (about 11 km).
    private val line = MeasuredLine(listOf(LatLng(3.0, 101.6), LatLng(3.1, 101.6)))

    @Test fun parsesTheFile() {
        assertEquals(6, pois.size)
        assertEquals("Nasi Kerabu Kak Yah", pois.last().brandName)
        assertEquals(PoiCategory.COFFEE, pois[4].category)
        assertEquals("", pois[3].brand)
    }

    @Test fun nextPetrolAheadInOrder() {
        val hits = Pois.ahead(line, alongM = 500.0, pois = pois, category = PoiCategory.FUEL)
        assertEquals(listOf("Petronas A", "Shell B"), hits.map { it.poi.name })   // the one behind and the far one are left out
        assertTrue(hits[0].aheadM!! in 500.0..700.0)
        assertTrue(hits[0].detourS in 60.0..120.0)
    }

    @Test fun nearestWithoutARoute() {
        val hits = Pois.near(LatLng(3.0, 101.6), pois, PoiCategory.FUEL, max = 2)
        assertEquals(listOf("Petron Behind", "Petronas A"), hits.map { it.poi.name })
    }
}
