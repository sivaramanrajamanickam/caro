package app.caro.core

import app.caro.core.model.Lane
import app.caro.core.model.Maneuver
import app.caro.core.model.ManeuverType
import app.caro.core.nav.Instructions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanePlanTests {
    private fun m(type: ManeuverType, mod: String?, at: Double, lanes: List<Lane> = emptyList()) =
        Maneuver(type, mod, Fixtures.KL, 90, 90, null, "Jalan Test", null, null, at, lanes)

    @Test fun slightBendsOnTheSameRoadNeedNoKeepRight() {
        assertNull(Instructions.sideFor(m(ManeuverType.TURN, "slight right", 500.0)))
        assertEquals("right", Instructions.sideFor(m(ManeuverType.OFF_RAMP, "slight right", 500.0)))
    }

    @Test fun picksTheLaneThatAlsoSuitsTheNextTurn() {
        // Straight through a junction on 4 lanes (lanes 2-4 go straight), then a left turn only 150 m later.
        val lanes = listOf(Lane(listOf("left"), false), Lane(listOf("straight"), true), Lane(listOf("straight"), true), Lane(listOf("straight", "right"), true))
        val ms = listOf(m(ManeuverType.TURN, "straight", 1000.0, lanes), m(ManeuverType.TURN, "left", 1150.0), m(ManeuverType.ARRIVE, null, 2000.0))
        val p = Instructions.planLanes(ms, 0)!!
        assertEquals(listOf(1, 2), p.lanes.indices.filter { p.lanes[it].preferred })
        assertEquals("left", p.thenSide)
        val say = Instructions.planAdvice(p)!!
        assertTrue(say, "lanes 2-3 of 4" in say && "left turn" in say)
    }

    @Test fun estimatesLanesOnWideRoadsWithoutLaneData() {
        val ms = listOf(m(ManeuverType.OFF_RAMP, "slight left", 3000.0), m(ManeuverType.ARRIVE, null, 5000.0))
        val p = Instructions.planLanes(ms, 0, 25.0, laneCount = 4)!!
        assertEquals("left", p.side)
        assertEquals(listOf(0, 1), p.lanes.indices.filter { p.lanes[it].preferred })
    }
}
