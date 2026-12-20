package app.caro.core

import app.caro.core.geo.LatLng
import app.caro.core.geo.MeasuredLine
import app.caro.core.score.TollPricing
import app.caro.core.score.TollTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TollPriceTests {
    // A highway running north along lon 101.6: plazas A (3.00), B (3.05), C (3.10). A barrier plaza X on another highway at 3.20.
    private val table = TollTable.parse("""
        {"ratesFrom":"2026-08-31","highways":{"1":"PLUS","7":"Other"},
         "plazas":[[1,10,"A",[[3.0,101.6002]]],[1,11,"B",[[3.05,101.6003],[3.0501,101.5997]]],[1,12,"C",[[3.1,101.6]]],
                   [7,70,"X",[[3.2,101.6]]],[7,71,"Y",[[3.3,101.6]]],[1,13,"FAR",[[3.05,101.7]]],
                   [2,201,"KEMUNING",[[3.4,101.6]]],[2,202,"SUNWAY",[[3.45,101.6001]]]],
         "flat":[[2,201,200,300,400,100,150],[2,202,160,-1,-1,80,120]],
         "rates":[[1,10,12,550,1000,1500,280,300],[1,10,11,300,600,900,150,170],[7,70,71,200,400,-1,100,100]]}
    """.trimIndent())

    @Test fun entryToFarthestExitOnClosedSystem() {
        val line = MeasuredLine(listOf(LatLng(2.99, 101.6), LatLng(3.11, 101.6)))
        val p = TollPricing.price(line, table)!!
        assertEquals(550, p.sen)            // A -> C, not A -> B + B -> C
        assertEquals(3, p.plazasPriced)
        assertEquals(1000, TollPricing.price(line, table, vehicleClass = 2)!!.sen)
    }

    @Test fun twoHighwaysAddUp() {
        val line = MeasuredLine(listOf(LatLng(2.99, 101.6), LatLng(3.31, 101.6)))
        assertEquals(550 + 200, TollPricing.price(line, table)!!.sen)
        // Class 3 has no rate on the second highway: only the first is counted.
        assertEquals(1500, TollPricing.price(line, table, vehicleClass = 3)!!.sen)
    }

    @Test fun shortTripAndNoTolls() {
        assertEquals(300, TollPricing.price(MeasuredLine(listOf(LatLng(2.99, 101.6), LatLng(3.06, 101.6))), table)!!.sen)
        assertNull(TollPricing.price(MeasuredLine(listOf(LatLng(2.99, 101.65), LatLng(3.2, 101.65))), table))
    }

    @Test fun openSystemPlazasChargeFlatRates() {
        val line = MeasuredLine(listOf(LatLng(3.39, 101.6), LatLng(3.46, 101.6)))
        val p = TollPricing.price(line, table)!!
        assertEquals(200 + 160, p.sen)
        assertEquals(2, p.plazasPriced)
        assertEquals(300, TollPricing.price(line, table, vehicleClass = 2)!!.sen)   // Sunway has no class 2 rate
        // A whole trip: closed PLUS part, barrier pair, then two open plazas.
        val all = MeasuredLine(listOf(LatLng(2.99, 101.6), LatLng(3.46, 101.6)))
        assertEquals(550 + 200 + 200 + 160, TollPricing.price(all, table)!!.sen)
    }

    @Test fun chargesArePaidAtTheExitOrAtOpenPlazas() {
        val all = MeasuredLine(listOf(LatLng(2.99, 101.6), LatLng(3.46, 101.6)))
        val c = TollPricing.charges(all, table)
        assertEquals(listOf(550, 200, 200, 160), c.map { it.sen })
        assertEquals("C", c[0].plaza)                      // closed system: paid at the exit, C
        assertEquals(listOf("C", "Y", "Kemuning", "Sunway"), c.map { it.plaza })
        org.junit.Assert.assertTrue(c.zipWithNext().all { (a, b) -> a.alongM < b.alongM })
    }
}
