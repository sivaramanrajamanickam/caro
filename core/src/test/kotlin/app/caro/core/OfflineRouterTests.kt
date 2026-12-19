package app.caro.core

import app.caro.core.geo.LatLng
import app.caro.core.model.ManeuverType
import app.caro.core.route.OfflineRouter
import app.caro.core.route.RoadGraph
import app.caro.core.route.RoadTiles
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
}
