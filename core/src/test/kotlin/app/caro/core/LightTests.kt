package app.caro.core

import app.caro.core.nav.Fix
import app.caro.core.nav.LightPenalty
import app.caro.core.nav.LightWaits
import app.caro.core.nav.LightWatcher
import app.caro.core.nav.TrafficLights
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightTests {
    private val monday8am = java.time.OffsetDateTime.of(2026, 12, 21, 8, 0, 0, 0, java.time.ZoneOffset.ofHours(8)).toInstant().toEpochMilli()

    private fun drive(watcher: LightWatcher, t0: Long, stopS: Int) {
        // East along the straight test road: light at 1000 m. Approach at 12 m/s, stop 10 m before it, then go on.
        var t = t0; var x = 700.0
        while (x < 990) { watcher.update(Fix(t, Fixtures.offset(Fixtures.KL, x, 0.0), 5.0, 12.0, 90.0)); x += 12; t += 1000 }
        repeat(stopS) { watcher.update(Fix(t, Fixtures.offset(Fixtures.KL, 990.0, 0.0), 5.0, 0.0, 90.0)); t += 1000 }
        while (x < 1200) { watcher.update(Fix(t, Fixtures.offset(Fixtures.KL, x, 0.0), 5.0, 12.0, 90.0)); x += 12; t += 1000 }
    }

    @Test fun learnsHowLongALightKeepsDriversWaiting() {
        val lights = TrafficLights(listOf(Fixtures.offset(Fixtures.KL, 1000.0, 0.0), Fixtures.offset(Fixtures.KL, 3000.0, 300.0)))
        val waits = LightWaits()
        val got = ArrayList<Double>()
        val w = LightWatcher(lights) { id, t, s -> got += s; waits.add(id, t, s) }
        drive(w, monday8am, 60)
        drive(w, monday8am + 86_400_000, 50)
        drive(w, monday8am + 2 * 86_400_000, 0)   // green
        assertEquals(3, got.size)
        assertEquals(60.0, got[0], 2.0); assertEquals(0.0, got[2], 1.0)
        val id = lights.id(0)
        val e = waits.expected(id, monday8am)!!
        assertTrue("$e", e in 25.0..40.0)
        assertNull(waits.expected(lights.id(1), monday8am))
        // Survives saving.
        assertEquals(e, LightWaits.parse(waits.serialize()).expected(id, monday8am)!!, 0.2)
    }

    @Test fun learnedLightsChangeRouteTimesAndShowAhead() {
        val r = Fixtures.straightRoute()
        val lights = TrafficLights(listOf(Fixtures.offset(Fixtures.KL, 1000.0, 3.0)))
        assertEquals(1, lights.on(r.line).size)
        val waits = LightWaits()
        repeat(6) { waits.add(lights.id(0), monday8am, 90.0) }
        val on = lights.on(r.line)
        val (d, s) = LightPenalty.ahead(on, lights, waits, 700.0, monday8am)!!
        assertEquals(300.0, d, 10.0); assertTrue(s > 50)
    }
}
