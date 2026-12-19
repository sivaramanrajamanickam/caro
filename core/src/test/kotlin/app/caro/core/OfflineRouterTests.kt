package app.caro.core

import app.caro.core.geo.LatLng
import app.caro.core.model.ManeuverType
import app.caro.core.route.OfflineRouter
import app.caro.core.route.RoadGraph
import app.caro.core.route.RoadTiles
import app.caro.core.route.SpeedLimitProfile
import app.caro.core.route.Vehicle
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * tiny-graph.bin is routing/build_graph.py run on a small made-up map:
 *   1 --- 2 --- 3      Jalan Utama (primary, two-way) along the bottom
 *         |      \
 *         4 ---> 5     Jalan Satu (2-4) and Jalan Dua (4->5, one-way) are slow unclassified roads,
 *                       Jalan Tiga (5-6-3) is tertiary, Jalan Empat runs south from 3.
 */
class OfflineRouterTests {
    private val graph = RoadGraph(ByteBuffer.wrap(javaClass.getResourceAsStream("/tiny-graph.bin")!!.readBytes()))
    private val router = OfflineRouter(graph)
    private val n1 = LatLng(3.0, 101.0001); private val n4 = LatLng(3.005, 101.005); private val n5 = LatLng(3.005, 101.0099)

    @Test fun readsTheFile() {
        assertEquals(6, graph.nodeCount)
        assertEquals(11, graph.edgeCount)   // 5 roads, one of them one-way
        assertEquals(3, graph.arms(1))
    }

    @Test fun takesTheFasterMainRoadNotTheShorterSideStreet() {
        val r = router.route(listOf(n1, n5), alternatives = 0).single()
        assertTrue(r.maneuvers.joinToString { it.roadName }, r.maneuvers.any { it.roadName == "Jalan Tiga" })
        assertTrue(r.maneuvers.none { it.roadName == "Jalan Dua" })
        assertEquals(OfflineRouter.SOURCE, r.source)
        assertTrue(r.baseDurationS in 80.0..200.0)
    }

    @Test fun neverDrivesAgainstAOneWay() {
        val r = router.route(listOf(n5, n4), alternatives = 0).single()
        assertTrue(r.maneuvers.none { it.type != ManeuverType.DEPART && it.roadName == "Jalan Dua" })
        assertTrue(r.distanceM > 1500)   // round by Jalan Tiga, Utama and Satu
    }

    @Test fun offersARealAlternative() {
        val rs = router.route(listOf(n1, n5), alternatives = 2)
        assertEquals(2, rs.size)
        assertTrue(rs[1].maneuvers.any { it.roadName == "Jalan Dua" })
        assertTrue(rs[1].baseDurationS > rs[0].baseDurationS)
    }

    @Test fun segmentIdsUseOsmJunctionsLikeTheServer() {
        val r = router.route(listOf(n1, n5), alternatives = 0).single()
        // Junctions 2 and 3 both have 3 arms are real junctions: the stretch between them is learnable as "2-3".
        val mid = r.segments.filter { it.complete }.map { it.id }
        assertTrue(mid.toString(), "2-3" in mid)
    }

    @Test fun saysTheTurns() {
        val r = router.route(listOf(n1, n4), alternatives = 0).single()
        val turn = r.maneuvers.first { it.type == ManeuverType.TURN }
        assertEquals("left", turn.modifier)        // heading east, turn north
        assertEquals("Jalan Satu", turn.roadName)
        assertEquals(ManeuverType.ARRIVE, r.maneuvers.last().type)
        assertTrue(turn.distanceAlongM in 500.0..600.0)
    }

    @Test fun avoidsTollsWhenAsked() {
        // No toll roads on this map: excluding them changes nothing; excluding everything finds nothing.
        assertEquals(1, router.route(listOf(n1, n5), 0, setOf("toll")).size)
        assertTrue(router.route(listOf(n1, n5), 0, setOf("motorway")).isNotEmpty())
    }

    private fun tiles(): List<RoadGraph> = listOf("748_25252", "750_25250", "750_25251", "750_25252", "751_25251", "751_25252")
        .map { RoadGraph(ByteBuffer.wrap(javaClass.getResourceAsStream("/tiny-tiles/tile_$it.bin")!!.readBytes())) }

    @Test fun joinedTilesRouteLikeTheWholeMap() {
        val merged = RoadGraph.merge(tiles())
        assertEquals(graph.nodeCount, merged.nodeCount)
        assertEquals(graph.edgeCount, merged.edgeCount)
        val a = OfflineRouter(merged).route(listOf(n1, n5), alternatives = 2)
        val b = router.route(listOf(n1, n5), alternatives = 2)
        assertEquals(b.size, a.size)
        assertEquals(b[0].distanceM, a[0].distanceM, 1.0)
        assertEquals(b[0].segments.map { it.id }, a[0].segments.map { it.id })
        // A tile loaded twice changes nothing.
        assertEquals(graph.edgeCount, RoadGraph.merge(tiles() + tiles()).edgeCount)
    }

    @Test fun onlySomeTilesStillRoutesInside() {
        // Without the tiles of the north-east corner the one-way and Jalan Tiga's top are missing: no way to n5.
        val part = RoadGraph.merge(tiles().take(3))
        assertTrue(OfflineRouter(part).route(listOf(n1, LatLng(3.0, 101.0095)), 0).isNotEmpty())
    }

    @Test fun tilesAlongARoute() {
        val t = RoadTiles.forRoute(listOf(LatLng(3.1, 101.6), LatLng(3.5, 101.6)), 10_000.0, 0.2)
        assertTrue(t.toString(), "15_508" in t && "17_508" in t && "15_507" in t)
        assertTrue(t.size in 6..12)
    }

    @Test fun viaPointsMakeOneRoute() {
        val r = router.route(listOf(n1, n4, n5), alternatives = 2)
        assertEquals(1, r.size)
        assertTrue(r[0].maneuvers.any { it.roadName == "Jalan Dua" })
    }

    // rules-graph.bin: a clockwise roundabout (west, north, east, south arms) and, further north-east, a crossroads with
    // traffic lights, a mapped "no left turn" from Jalan W into Jalan N, Jalan E signposted 90 km/h, and a loop road
    // (Jalan Pusing) from the end of Jalan E round to the end of Jalan N.
    private val rules = RoadGraph(ByteBuffer.wrap(javaClass.getResourceAsStream("/rules-graph.bin")!!.readBytes()))
    private val rulesRouter = OfflineRouter(rules)

    @Test fun roundaboutSaysTheExit() {
        val r = rulesRouter.route(listOf(LatLng(3.1, 101.0905), LatLng(3.0905, 101.1)), 0).single()
        val m = r.maneuvers.filter { it.type == ManeuverType.ROUNDABOUT }
        assertEquals(r.maneuvers.joinToString { "${it.type} ${it.exit} ${it.roadName}" }, 1, m.size)
        assertEquals(3, m[0].exit)                      // west -> south, going clockwise: north, east, south
        assertEquals("Jalan Selatan", m[0].roadName)
        assertTrue(r.maneuvers.none { it.type == ManeuverType.TURN })
        val left = rulesRouter.route(listOf(LatLng(3.1, 101.0905), LatLng(3.1095, 101.1)), 0).single()
        assertEquals(1, left.maneuvers.first { it.type == ManeuverType.ROUNDABOUT }.exit)
    }

    @Test fun obeysTurnBans() {
        // Heading east on Jalan W, left into Jalan N is banned: go on along Jalan E and round by Jalan Pusing.
        val r = rulesRouter.route(listOf(LatLng(3.2, 101.1955), LatLng(3.2045, 101.2)), 0).single()
        assertTrue(r.maneuvers.joinToString { it.roadName }, r.maneuvers.any { it.roadName == "Jalan Pusing" })
        assertTrue(r.distanceM > 1500)
        // The other way round (from Jalan S, right into Jalan N... straight on) is fine.
        val ok = rulesRouter.route(listOf(LatLng(3.1955, 101.2), LatLng(3.2045, 101.2)), 0).single()
        assertTrue(ok.distanceM < 1200)
    }

    @Test fun trafficLightsAndSpeedLimits() {
        val e = (0 until rules.edgeCount).first { rules.name(it) == "Jalan W" && rules.osm(rules.to(it)) == 200L }
        assertTrue(rules.timeS(e) > rules.distM(e) / (50 / 3.6) + 10)     // 12 s waiting at the light
        val east = (0 until rules.edgeCount).first { rules.name(it) == "Jalan E" }
        assertEquals(90, rules.limit(east))
        assertEquals(0, rules.limit(e))
        val line = listOf(LatLng(3.2, 101.1955), LatLng(3.2, 101.2), LatLng(3.2, 101.2045))
        val prof = SpeedLimitProfile.along(line, rules)
        assertEquals(null, prof.at(200.0))
        assertEquals(90, prof.at(800.0))
    }

    @Test fun bansSurviveTiling() {
        val merged = RoadGraph.merge(listOf(rules))
        assertEquals(1, merged.banCount)
        val r = OfflineRouter(merged).route(listOf(LatLng(3.2, 101.1955), LatLng(3.2045, 101.2)), 0).single()
        assertTrue(r.maneuvers.any { it.roadName == "Jalan Pusing" })
    }

    // Further east on rules-graph.bin: a motorcycle-only path (Lorong Motosikal) next to a long road for everyone,
    // and a road closed to motorcycles (Terowong Kereta) next to an old road for everyone.
    @Test fun motorcyclesTakeTheirOwnLanes() {
        val a = LatLng(3.3, 101.3002); val b = LatLng(3.3, 101.3048)
        val car = rulesRouter.route(listOf(a, b), 0).single()
        val moto = rulesRouter.route(listOf(a, b), 0, vehicle = Vehicle.MOTORCYCLE).single()
        assertTrue(car.distanceM > 2_000)                       // cars go round on Jalan Jauh
        assertTrue(moto.distanceM < 700)                        // riders take the lane
        assertTrue(moto.segments.any { it.roadName == "Lorong Motosikal" })
        assertTrue(car.segments.none { it.roadName == "Lorong Motosikal" })
    }

    @Test fun motorcyclesKeepOffClosedRoads() {
        val a = LatLng(3.4, 101.4002); val b = LatLng(3.4, 101.4048)
        val car = rulesRouter.route(listOf(a, b), 0).single()
        val moto = rulesRouter.route(listOf(a, b), 0, vehicle = Vehicle.MOTORCYCLE).single()
        assertTrue(car.segments.any { it.roadName == "Terowong Kereta" })
        assertTrue(moto.segments.none { it.roadName == "Terowong Kereta" })
        assertTrue(moto.distanceM > 2_000)
        val tunnel = (0 until rules.edgeCount).first { rules.name(it) == "Terowong Kereta" }
        assertTrue(rules.noMotorcycles(tunnel) && !rules.noCars(tunnel))
        // Access marks survive joining tiles.
        val merged = RoadGraph.merge(listOf(rules))
        assertTrue(merged.noMotorcycles((0 until merged.edgeCount).first { merged.name(it) == "Terowong Kereta" }))
        assertTrue(merged.noCars((0 until merged.edgeCount).first { merged.name(it) == "Lorong Motosikal" }))
    }
}
