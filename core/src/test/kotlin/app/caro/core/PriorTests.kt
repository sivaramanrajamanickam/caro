package app.caro.core

import app.caro.core.learn.DrivingProfile
import app.caro.core.geo.LatLng
import app.caro.core.model.RoadSegment
import app.caro.core.nav.Fix
import app.caro.core.predict.Condition
import app.caro.core.predict.JunctionModel
import app.caro.core.predict.RushHour
import app.caro.core.predict.RoadKind
import app.caro.core.predict.SegmentPredictor
import app.caro.core.score.Odds
import app.caro.core.time.TimeContext
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class PriorTests {
    private fun check(c: Boolean, msg: String = "") = org.junit.Assert.assertTrue(msg, c)
    private fun seg(speedKmh: Double, arms: Int, turn: Double, lanes: Int = 0, len: Double = 800.0) = RoadSegment(
        id = "1-2", fromNode = 1, toNode = 2, startIndex = 0, endIndex = 1, startDistanceM = 0.0, lengthM = len,
        baseDurationS = len / (speedKmh / 3.6), roadName = "Jalan Ujian", classes = emptySet(), complete = true,
        headingChangeDeg = 0.0, endArms = arms, endTurnDeg = turn, endLanes = lanes)

    private val kl = ZoneId.of("Asia/Kuala_Lumpur")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, kl).toInstant().toEpochMilli()

    @Test fun rushHourPeaksOnWeekdayEveningsOnly() {
        val pm = RushHour.factor(RoadKind.ARTERIAL, 3, 18 * 4, true)
        val noon = RushHour.factor(RoadKind.ARTERIAL, 3, 11 * 4, true)
        val sundayPm = RushHour.factor(RoadKind.ARTERIAL, 7, 18 * 4, false)
        check(pm > 1.45, "evening peak $pm")
        check(noon < 1.08, "midday $noon")
        check(sundayPm < 1.15, "Sunday evening $sundayPm")
        check(RushHour.factor(RoadKind.LOCAL, 3, 18 * 4, true) < pm)
    }

    @Test fun rightTurnAtBigJunctionWaitsLongerThanStraight() {
        val d = DrivingProfile()
        val straight = JunctionModel.at(seg(60.0, 4, 0.0), 1.0, d)
        val right = JunctionModel.at(seg(60.0, 4, 90.0), 1.0, d)
        val none = JunctionModel.at(seg(60.0, 2, 0.0), 1.0, d)
        val expressway = JunctionModel.at(seg(100.0, 3, 0.0), 1.0, d)
        assertEquals(0.0, none.expectedS, 1e-9)
        assertEquals(0.0, expressway.signalProbability, 1e-9)
        check(right.expectedS > straight.expectedS + 10, "right ${right.expectedS} vs straight ${straight.expectedS}")
        // Average, not worst case: well under a full 2-minute red.
        check(straight.expectedS in 15.0..60.0, "straight ${straight.expectedS}")
        check(JunctionModel.at(seg(60.0, 4, 0.0), 1.55, d).expectedS > straight.expectedS)
    }

    @Test fun coldStartAddsJunctionAndRushTime() {
        val p = SegmentPredictor(TimeContext())
        val s = seg(60.0, 4, 90.0)
        val peak = p.predict(s, at(2026, 12, 9, 18, 15), at(2026, 12, 9, 18, 0), Condition.NORMAL, null, null)
        val night = p.predict(s, at(2026, 12, 9, 23, 0), at(2026, 12, 9, 23, 0), Condition.NORMAL, null, null)
        check(peak.meanS > night.meanS * 1.3, "peak ${peak.meanS} night ${night.meanS}")
        check(night.meanS > s.baseDurationS + 20, "night still includes the junction: ${night.meanS} vs ${s.baseDurationS}")
    }

    @Test fun drivingProfileLearnsHarderAcceleration() {
        val fixes = ArrayList<Fix>()
        var t = 0L; var v = 0.0
        repeat(6) {
            while (v < 16) { v += 2.5; t += 1000; fixes += Fix(t, LatLng(3.0, 101.0), 5.0, v, 90.0) }   // 2.5 m/s^2 away
            while (v > 2) { v -= 3.0; t += 1000; fixes += Fix(t, LatLng(3.0, 101.0), 5.0, v, 90.0) }    // 3 m/s^2 braking
        }
        val p = DrivingProfile().update(fixes)
        check(p.accelMps2 > 2.0, "accel ${p.accelMps2}")
        check(p.brakeMps2 > 2.5, "brake ${p.brakeMps2}")
        check(p.stopLossS(14.0) < DrivingProfile().stopLossS(14.0))
    }

    @Test fun oddsBehaveSensibly() {
        assertEquals(0.5, Odds.phi(0.0), 1e-6)
        assertEquals(0.8413, Odds.phi(1.0), 1e-3)
        val clear = Odds.chanceFaster(1000.0, 60.0, 1300.0, 60.0)
        val close = Odds.chanceFaster(1000.0, 120.0, 1030.0, 120.0)
        check(clear > 0.99); check(close in 0.5..0.65)
        // Shared road makes the same gap more certain.
        check(Odds.chanceFaster(1000.0, 120.0, 1060.0, 120.0, 0.8) > Odds.chanceFaster(1000.0, 120.0, 1060.0, 120.0, 0.0))
    }
}

class SearchQueryTests {
    @Test fun expandsMalaysianShortForms() {
        val v = app.caro.core.search.MalaysianQuery.variants("SMK Malim")
        org.junit.Assert.assertEquals("SMK Malim", v[0])
        org.junit.Assert.assertTrue(v.toString(), v.any { it == "sekolah menengah kebangsaan malim" })
        val back = app.caro.core.search.MalaysianQuery.variants("Sekolah Kebangsaan Bukit Baru")
        org.junit.Assert.assertTrue(back.toString(), back.any { it.startsWith("SK ") })
        org.junit.Assert.assertTrue(app.caro.core.search.MalaysianQuery.variants("Tmn Merdeka").any { it == "taman merdeka" })
    }

    @Test fun nearbyMatchBeatsFarFamousOne() {
        data class R(val name: String, val km: Double, val order: Int)
        val items = listOf(R("Sekolah Menengah Kebangsaan Malim", 180.0, 0), R("SMK Malim", 4.0, 3), R("Malim Nawar", 2.0, 1))
        val ranked = app.caro.core.search.MalaysianQuery.rank("SMK Malim", items, { it.name }, { it.km * 1000 }, { it.order })
        org.junit.Assert.assertEquals("SMK Malim", ranked[0].name)
        org.junit.Assert.assertEquals("Malim Nawar", ranked.last().name)
    }
}

class SharedLocationTests {
    private val S = app.caro.core.search.SharedLocation
    @Test fun readsCommonShareFormats() {
        val g = S.parse("https://www.google.com/maps/place/Sekolah+Menengah+Kebangsaan+Malim/@2.2401,102.2601,17z/data=!3m1!4b1!4m6!3m5!1s0x0:0x0!8m2!3d2.2405!4d102.2610")
        org.junit.Assert.assertEquals(2.2405, g.position!!.lat, 1e-6); org.junit.Assert.assertEquals(102.2610, g.position!!.lon, 1e-6)
        org.junit.Assert.assertEquals("Sekolah Menengah Kebangsaan Malim", g.name)
        val geo = S.parse("geo:3.1390,101.6869?q=3.1390,101.6869(Rumah Ali)")
        org.junit.Assert.assertEquals(3.1390, geo.position!!.lat, 1e-6); org.junit.Assert.assertEquals("Rumah Ali", geo.name)
        val plain = S.parse("Meet here 3.0738, 101.5183")
        org.junit.Assert.assertEquals(101.5183, plain.position!!.lon, 1e-6)
        val short = S.parse("SMK Malim\nJalan Malim Jaya, 75250 Melaka\nhttps://maps.app.goo.gl/AbCdEf123")
        org.junit.Assert.assertNull(short.position)
        org.junit.Assert.assertEquals("https://maps.app.goo.gl/AbCdEf123", short.shortLink)
        org.junit.Assert.assertEquals("SMK Malim", short.name)
        org.junit.Assert.assertEquals("Jalan Malim Jaya, 75250 Melaka", short.address)
        org.junit.Assert.assertEquals(101.5183, S.coordinates("https://www.google.com/maps/search/3.0738,+101.5183?entry=tts")!!.lon, 1e-6)
        org.junit.Assert.assertEquals(3.0738, S.coordinates("https://www.google.com/maps/search/3.0738%2C%20101.5183")!!.lat, 1e-6)
        org.junit.Assert.assertEquals("SMK Malim", S.nameFromUrl("https://maps.google.com/maps?q=SMK+Malim&ftid=0x31d1f:0x9a"))
        val textOnly = S.parse("Masjid Negara, Kuala Lumpur")
        org.junit.Assert.assertNull(textOnly.position); org.junit.Assert.assertEquals("Masjid Negara, Kuala Lumpur", textOnly.name)
    }
}

class LaneAdviceTests {
    @Test fun advisesLeftLaneBeforeLeftTurnOnWideRoadWithoutLaneData() {
        val n = 41
        val pts = (0 until n).map { if (it <= 30) Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) else Fixtures.offset(Fixtures.KL, 1500.0, (it - 30) * 50.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(30, "turn", "left", "Jalan B"), Fixtures.Step(40, "arrive", null, "Jalan B"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, setOf(30), steps), "t").single()
        val tracker = app.caro.core.nav.RouteTracker(r, null); val planner = app.caro.core.nav.AlertPlanner(r, null)
        val lane = ArrayList<Pair<Double, String>>()
        var t = 0L
        for (x in 0..1500 step 20) {
            val st = tracker.update(app.caro.core.nav.Fix(t, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 14.0, 90.0)); t += 1400
            planner.alerts(st).filter { it.kind == app.caro.core.nav.AlertKind.LANE }.forEach { lane += st.distanceToManeuverM to it.text }
        }
        org.junit.Assert.assertTrue(lane.toString(), lane.any { it.second.startsWith("Move to the left lane") && it.first in 100.0..320.0 })
        org.junit.Assert.assertEquals(lane.toString(), 1, lane.size)
    }
}

class CorridorTests {
    @org.junit.Test
    fun corridorCoversRouteWithFiveKmMargin() {
        // Ipoh -> Tapah-ish diagonal, ~60 km.
        val route = (0..60).map { app.caro.core.geo.LatLng(4.6 - it * 0.0045, 101.08 + it * 0.0010) }
        val boxes = app.caro.core.geo.RouteCorridor.boxes(route)
        org.junit.Assert.assertTrue(boxes.size in 3..20)
        // Every route point, and a point 4.5 km east of each, is inside some box.
        for (p in route) {
            val east = app.caro.core.geo.LatLng(p.lat, p.lon + 4_500 / 111_000.0)
            org.junit.Assert.assertTrue(boxes.any { it.contains(p) })
            org.junit.Assert.assertTrue(boxes.any { it.contains(east) })
        }
        // A point 12 km away is not.
        org.junit.Assert.assertFalse(boxes.any { it.contains(app.caro.core.geo.LatLng(4.4, 101.08 + 0.2)) })
        val tiles = app.caro.core.geo.RouteCorridor.tileEstimate(boxes, 5, 14)
        org.junit.Assert.assertTrue("tiles=$tiles", tiles in 50..3000)
    }
}

class RoadLevelTests {
    private fun ll(n: Double, e: Double) = app.caro.core.geo.LatLng(4.6 + n / 111_320.0, 101.1 + e / 111_000.0)

    // Flyover goes straight on (bridge), the ground road drifts 15 m to the left then runs alongside.
    private val flyover = app.caro.core.nav.RoadPiece(1, listOf(ll(50.0, 0.0), ll(500.0, 0.0)))
    private val ground = app.caro.core.nav.RoadPiece(0, listOf(ll(0.0, 0.0), ll(50.0, 0.0), ll(150.0, -15.0), ll(500.0, -15.0)))
    private val crossRoad = app.caro.core.nav.RoadPiece(0, listOf(ll(300.0, -100.0), ll(300.0, 100.0)), "primary")   // what the flyover passes over

    @org.junit.Test
    fun routeBelowTheFlyoverSaysStayLow() {
        val route = app.caro.core.geo.MeasuredLine(listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(50.0, 0.0), ll(150.0, -15.0), ll(500.0, -15.0)))
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.STAY_LOW, app.caro.core.nav.RoadLevels.decide(route, 200.0, listOf(flyover, ground, crossRoad)))
    }

    @org.junit.Test
    fun routeOnTheFlyoverSaysGoUp() {
        val route = app.caro.core.geo.MeasuredLine(listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(500.0, 0.0)))
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.UP, app.caro.core.nav.RoadLevels.decide(route, 200.0, listOf(flyover, ground, crossRoad)))
        // The same bridge over a river (no road under it) is just road for the driver: no "go up" call.
        org.junit.Assert.assertNull(app.caro.core.nav.RoadLevels.decide(route, 200.0, listOf(flyover, ground)))
    }

    @org.junit.Test
    fun stackedRoadsOrPlainBridgeGiveNoHint() {
        val route = app.caro.core.geo.MeasuredLine(listOf(ll(-200.0, 0.0), ll(500.0, 0.0)))
        val below = app.caro.core.nav.RoadPiece(0, listOf(ll(0.0, 1.0), ll(500.0, 1.0)))   // directly underneath
        org.junit.Assert.assertNull(app.caro.core.nav.RoadLevels.decide(route, 200.0, listOf(flyover, below)))
        org.junit.Assert.assertNull(app.caro.core.nav.RoadLevels.decide(route, 200.0, listOf(flyover)))   // river bridge, nothing else
    }
}

class LevelAlertTests {
    @org.junit.Test
    fun plannerAnnouncesStayLowBeforeTheFlyover() {
        val n = 41
        val pts = (0 until n).map { if (it <= 30) Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) else Fixtures.offset(Fixtures.KL, 1500.0, (it - 30) * 50.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(30, "turn", "left", "Jalan B"), Fixtures.Step(40, "arrive", null, "Jalan B"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, setOf(30), steps), "t").single()
        val tracker = app.caro.core.nav.RouteTracker(r, null); val planner = app.caro.core.nav.AlertPlanner(r, null)
        val at = 1500.0
        org.junit.Assert.assertTrue(planner.levelChecksDue(800.0, 0).any { kotlin.math.abs(it - at) < 5 })
        val due = planner.levelChecksDue(800.0, 0).first { kotlin.math.abs(it - at) < 5 }
        // Map: the road we take (ground) goes north; a flyover starts 50 m in, 15 m to the east.
        val ground = app.caro.core.nav.RoadPiece(0, (0..10).map { Fixtures.offset(Fixtures.KL, 1500.0, it * 50.0) })
        val flyover = app.caro.core.nav.RoadPiece(1, (1..10).map { Fixtures.offset(Fixtures.KL, 1515.0, it * 50.0) })
        val under = app.caro.core.nav.RoadPiece(0, listOf(Fixtures.offset(Fixtures.KL, 1450.0, 300.0), Fixtures.offset(Fixtures.KL, 1600.0, 300.0)), "secondary")
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.STAY_LOW, planner.checkLevel(due, listOf(ground, flyover, under), 0)?.hint)
        val texts = ArrayList<String>(); var t = 0L
        for (x in 0..1500 step 20) {
            val st = tracker.update(app.caro.core.nav.Fix(t, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 14.0, 90.0)); t += 1400
            planner.alerts(st).forEach { texts += it.text }
        }
        org.junit.Assert.assertTrue(texts.toString(), texts.any { "lower road" in it } && texts.any { it.startsWith("Stay low") })
    }
}

class StructureGuessTests {
    private fun ll(n: Double, e: Double) = app.caro.core.geo.LatLng(4.6 + n / 111_320.0, 101.1 + e / 110_640.0)
    private fun piece(vararg p: app.caro.core.geo.LatLng) = app.caro.core.nav.RoadPiece(0, p.toList())
    private val cross = piece(ll(200.0, -200.0), ll(200.0, 200.0))
    private fun infer(geo: List<app.caro.core.geo.LatLng>, pieces: List<app.caro.core.nav.RoadPiece>, junctionsN: List<Double>): app.caro.core.nav.LevelHint? {
        val line = app.caro.core.geo.MeasuredLine(geo)
        // junctions given as "north" metres -> along-distance on this route
        val js = junctionsN.map { n -> line.snap(ll(n, geo.minOf { (it.lon - 101.1) * 110_640.0 }.let { 0.0 }))!!.let { s ->
            (0 until 2000).map { it.toDouble() }.minBy { a -> kotlin.math.abs((line.pointAt(a).lat - 4.6) * 111_320.0 - n) } } }
        return app.caro.core.nav.RoadLevels.infer(line, 200.0, pieces + app.caro.core.nav.RoadPiece(0, geo), js)
    }

    @org.junit.Test
    fun routeMeetingTheCrossRoadWhileBranchFliesOverItStaysLow() {
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(100.0, -15.0), ll(200.0, -15.0), ll(500.0, -15.0), ll(650.0, 0.0), ll(900.0, 0.0))
        val flyover = piece(ll(0.0, 0.0), ll(900.0, 0.0))   // unmarked, carries straight on over the junction; we rejoin it later
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.STAY_LOW, infer(geo, listOf(flyover, cross), listOf(0.0, 200.0)))
    }

    @org.junit.Test
    fun routeCrossingWhereThereIsNoJunctionIsTheFlyover() {
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(900.0, 0.0))
        val slip = piece(ll(0.0, 0.0), ll(100.0, -15.0), ll(500.0, -15.0), ll(650.0, 0.0))   // the road beside the flyover, joining again
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.UP, infer(geo, listOf(slip, cross), listOf(0.0)))
    }

    @org.junit.Test
    fun trafficLightWithSlipLaneIsNotAFlyover() {
        // 4-way junction: route meets the cross road; a left-turn slip lane also ends at the cross road.
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(200.0, 0.0), ll(500.0, 0.0))
        val slipLane = piece(ll(0.0, 0.0), ll(150.0, -12.0), ll(200.0, -14.0))
        org.junit.Assert.assertNull(infer(geo, listOf(slipLane, cross), listOf(0.0, 200.0)))
    }

    @org.junit.Test
    fun oppositeCarriagewayIsNotABranch() {
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(200.0, 0.0), ll(500.0, 0.0))
        val otherSide = piece(ll(500.0, 12.0), ll(-200.0, 12.0))   // divided road, traffic the other way
        org.junit.Assert.assertNull(infer(geo, listOf(otherSide, cross), listOf(0.0, 200.0)))
    }

    @org.junit.Test
    fun roadCutOffAndReappearingAcrossTheRouteMeansWeGoOverIt() {
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(900.0, 0.0))
        val slip = piece(ll(0.0, 0.0), ll(100.0, -15.0), ll(500.0, -15.0), ll(650.0, 0.0))
        val west = piece(ll(200.0, -200.0), ll(200.0, -25.0))   // stops short of the route...
        val east = piece(ll(200.0, 20.0), ll(200.0, 200.0))     // ...and carries on 45 m later
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.UP, infer(geo, listOf(slip, west, east), listOf(0.0)))
    }

    @org.junit.Test
    fun forkThatNeverComesBackNeedsTwoClues() {
        // A fork drifting away (no "eye") with a single crossing clue: not enough for a guess.
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(900.0, 0.0))
        val fork = piece(ll(0.0, 0.0), ll(100.0, -15.0), ll(500.0, -30.0), ll(900.0, -200.0))
        org.junit.Assert.assertNull(infer(geo, listOf(fork, cross), listOf(0.0)))
    }

    @org.junit.Test
    fun smallRoadsAndSlipRoadsNeverGetAFlyoverGuess() {
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(900.0, 0.0))
        val line = app.caro.core.geo.MeasuredLine(geo)
        val js = listOf((0 until 2000).map { it.toDouble() }.minBy { a -> kotlin.math.abs((line.pointAt(a).lat - 4.6) * 111_320.0) })
        val beside = listOf(ll(0.0, 0.0), ll(100.0, -15.0), ll(500.0, -15.0), ll(650.0, 0.0))
        fun guess(own: String, branch: app.caro.core.nav.RoadPiece) = app.caro.core.nav.RoadLevels.infer(line, 200.0,
            listOf(branch, cross, app.caro.core.nav.RoadPiece(0, geo, own)), js)
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.UP, guess("primary", app.caro.core.nav.RoadPiece(0, beside, "primary")))
        org.junit.Assert.assertNull(guess("minor", app.caro.core.nav.RoadPiece(0, beside, "minor")))           // taman road
        org.junit.Assert.assertNull(guess("primary", app.caro.core.nav.RoadPiece(0, beside, "minor")))         // side lane off a main road
        org.junit.Assert.assertNull(guess("primary", app.caro.core.nav.RoadPiece(0, beside, "primary", ramp = true)))   // slip road
    }

    @org.junit.Test
    fun driversAnswersAreUsedForBothBranches() {
        val spot = app.caro.core.nav.Spot(4.6, 101.1, 0.0, "left")
        val rec = app.caro.core.nav.StructureRecord(4.6, 101.1, 5.0, "right", 1)   // the right branch is a flyover
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.STAY_LOW, app.caro.core.nav.RoadLevels.fromRecords(spot, listOf(rec)).first)
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.UP, app.caro.core.nav.RoadLevels.fromRecords(spot.copy(side = "right"), listOf(rec)).first)
        org.junit.Assert.assertTrue(app.caro.core.nav.RoadLevels.fromRecords(spot, listOf(rec.copy(level = app.caro.core.nav.StructureRecord.NONE))).second)
        org.junit.Assert.assertNull(app.caro.core.nav.RoadLevels.fromRecords(spot.copy(approachDeg = 180.0), listOf(rec)).first)
    }
}

class StackedRoadTests {
    private fun ll(n: Double, e: Double) = app.caro.core.geo.LatLng(4.6 + n / 111_320.0, 101.1 + e / 110_640.0)
    private fun piece(vararg p: app.caro.core.geo.LatLng) = app.caro.core.nav.RoadPiece(0, p.toList())

    @org.junit.Test
    fun routeKeepingStraightOverAStackedRoadIsTheFlyover() {
        // Route goes straight; the slip road swings 20 m left then comes back and runs right underneath us (no junction).
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(600.0, 0.0))
        val slip = piece(ll(0.0, 0.0), ll(80.0, -20.0), ll(150.0, -20.0))
        val below = piece(ll(150.0, -20.0), ll(200.0, -1.0), ll(400.0, -1.0))   // under the route from n=200
        val h = app.caro.core.nav.RoadLevels.infer(app.caro.core.geo.MeasuredLine(geo), 200.0, listOf(app.caro.core.nav.RoadPiece(0, geo), slip, below), listOf(200.0))
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.UP, h)
    }

    @org.junit.Test
    fun routeSwingingOutAndUnderTheStraightRoadStaysLow() {
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(80.0, -20.0), ll(150.0, -20.0), ll(200.0, -1.0), ll(600.0, -1.0))
        val flyover = piece(ll(0.0, 0.0), ll(600.0, 0.0))   // straight on, drawn over our road from n=200
        val h = app.caro.core.nav.RoadLevels.infer(app.caro.core.geo.MeasuredLine(geo), 200.0, listOf(app.caro.core.nav.RoadPiece(0, geo), flyover), listOf(200.0))
        org.junit.Assert.assertEquals(app.caro.core.nav.LevelHint.STAY_LOW, h)
    }
}

class ReportTests {
    @org.junit.Test
    fun freshAccidentOutweighsOldOneAndPoliceCostsNothing() {
        val k = app.caro.core.score.ReportPenalty
        org.junit.Assert.assertTrue(k.secondsFor(app.caro.core.score.ReportKind.ACCIDENT, 5.0, 1) > 300)
        org.junit.Assert.assertTrue(k.secondsFor(app.caro.core.score.ReportKind.ACCIDENT, 150.0, 1) < 60)
        org.junit.Assert.assertEquals(0.0, k.secondsFor(app.caro.core.score.ReportKind.POLICE, 1.0, 5), 0.0)
        org.junit.Assert.assertTrue(k.secondsFor(app.caro.core.score.ReportKind.JAM, 10.0, 4) > k.secondsFor(app.caro.core.score.ReportKind.JAM, 10.0, 1))
    }

    @org.junit.Test
    fun reportOnTheRouteIsAnnouncedAndOffRouteIsIgnored() {
        val n = 41
        val pts = (0 until n).map { Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(40, "arrive", null, "Jalan A"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, emptySet(), steps), "t").single()
        val tracker = app.caro.core.nav.RouteTracker(r, null); val planner = app.caro.core.nav.AlertPlanner(r, null)
        planner.reports = listOf(
            app.caro.core.score.RoadReport(app.caro.core.score.ReportKind.ACCIDENT, Fixtures.offset(Fixtures.KL, 1200.0, 20.0), 8.0),
            app.caro.core.score.RoadReport(app.caro.core.score.ReportKind.FLOOD, Fixtures.offset(Fixtures.KL, 1200.0, 400.0), 8.0))
        val texts = ArrayList<String>(); var t = 0L
        for (x in 0..1100 step 20) {
            val st = tracker.update(app.caro.core.nav.Fix(t, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 14.0, 90.0)); t += 1400
            planner.alerts(st).filter { it.kind == app.caro.core.nav.AlertKind.REPORT }.forEach { texts += it.text }
        }
        org.junit.Assert.assertEquals(texts.toString(), 1, texts.size)
        org.junit.Assert.assertTrue(texts.first(), texts.first().startsWith("Accident ahead"))
    }
}

class TollTests {
    @org.junit.Test
    fun tollOnRouteIsCountedOnceAndAnnounced() {
        val n = 41
        val pts = (0 until n).map { Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(40, "arrive", null, "Jalan A"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, emptySet(), steps), "t").single()
        val plazas = listOf(app.caro.core.score.TollPlaza(Fixtures.offset(Fixtures.KL, 1500.0, 10.0), "Plaza Tol A"),
            app.caro.core.score.TollPlaza(Fixtures.offset(Fixtures.KL, 1520.0, -10.0), "Plaza Tol A"),   // other side of the same plaza
            app.caro.core.score.TollPlaza(Fixtures.offset(Fixtures.KL, 900.0, 300.0), "Far away"))
        val on = app.caro.core.score.ReportPenalty.tollsOn(r.line, plazas)
        org.junit.Assert.assertEquals(1, on.size)
        val tracker = app.caro.core.nav.RouteTracker(r, null); val planner = app.caro.core.nav.AlertPlanner(r, null)
        planner.tolls = on
        val texts = ArrayList<String>(); var t = 0L
        for (x in 0..1400 step 20) {
            val st = tracker.update(app.caro.core.nav.Fix(t, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 14.0, 90.0)); t += 1400
            planner.alerts(st).filter { "Toll" in it.text }.forEach { texts += it.text }
        }
        org.junit.Assert.assertEquals(texts.toString(), listOf("Toll plaza ahead in 1 km: Plaza Tol A").size, texts.size)
    }
}

class PuckTests {
    @org.junit.Test
    fun carNeverSlidesBackwardsButBigJumpsAndUTurnsAreAccepted() {
        val s = app.caro.core.nav.PuckSmoother()
        val a = Fixtures.offset(Fixtures.KL, 0.0, 0.0); val b = Fixtures.offset(Fixtures.KL, 50.0, 0.0)
        s.next(a, 90.0, 10.0); org.junit.Assert.assertEquals(b, s.next(b, 90.0, 10.0))
        org.junit.Assert.assertEquals(b, s.next(Fixtures.offset(Fixtures.KL, 30.0, 0.0), 90.0, 10.0))    // 20 m back: held
        val far = Fixtures.offset(Fixtures.KL, 300.0, 0.0)
        org.junit.Assert.assertEquals(far, s.next(far, 90.0, 10.0))                                      // big jump: accepted
        val back = Fixtures.offset(Fixtures.KL, 280.0, 0.0)
        org.junit.Assert.assertEquals(back, s.next(back, 270.0, 10.0))                                  // U-turn: accepted
    }

    @org.junit.Test
    fun leavingTheRouteShowsTheRealPositionInsteadOfHoldingAtTheJunction() {
        val n = 41
        val pts = (0 until n).map { Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(40, "arrive", null, "Jalan A"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, emptySet(), steps), "t").single()
        val t = app.caro.core.nav.RouteTracker(r, null)
        var time = 0L
        for (x in 0..500 step 20) { t.update(app.caro.core.nav.Fix(time, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 14.0, 90.0)); time += 1400 }
        // Turns off to the east: first fixes off the route are drawn where they are.
        val off = Fixtures.offset(Fixtures.KL, 505.0, 45.0)
        val st = t.update(app.caro.core.nav.Fix(time, off, 5.0, 14.0, 10.0))
        org.junit.Assert.assertTrue(app.caro.core.geo.Geo.distanceM(st.snapped, off) < 1.0)
    }
}

class AddressSearchTests {
    @org.junit.Test
    fun fullAddressGetsFallbackSearchesWithoutHouseNumber() {
        val f = app.caro.core.search.MalaysianQuery.addressFallbacks("No 12, Jln SS2/24, Tmn Sea, 47300 Petaling Jaya")
        org.junit.Assert.assertTrue(f.toString(), f.any { it.startsWith("Jln SS2/24") && "Petaling Jaya" in it })
        org.junit.Assert.assertTrue(f.toString(), f.none { it.contains("No 12") })
        org.junit.Assert.assertTrue(app.caro.core.search.MalaysianQuery.addressFallbacks("Tesco").isEmpty())
    }

    @org.junit.Test
    fun townInTheAddressAndPostcodeCount() {
        data class P(val name: String, val address: String, val km: Double)
        val items = listOf(P("Tesco", "Jalan Sungai Chua, 43000 Kajang, Selangor", 20.0), P("Tesco", "Jalan Ipoh, 51200 Kuala Lumpur", 3.0))
        val r = app.caro.core.search.MalaysianQuery.rank("Tesco Kajang", items, { it.name }, { it.km * 1000 }, { 0 }, { it.address })
        org.junit.Assert.assertEquals("Jalan Sungai Chua, 43000 Kajang, Selangor", r.first().address)
        val r2 = app.caro.core.search.MalaysianQuery.rank("Tesco 43000", items, { it.name }, { it.km * 1000 }, { 0 }, { it.address })
        org.junit.Assert.assertEquals("Jalan Sungai Chua, 43000 Kajang, Selangor", r2.first().address)
    }
}

class EtaTests {
    @org.junit.Test
    fun timeRemainingFollowsTheCurrentSpeed() {
        val n = 41
        val pts = (0 until n).map { Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(40, "arrive", null, "Jalan A"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, emptySet(), steps), "t").single()
        val t = app.caro.core.nav.RouteTracker(r, null)
        var time = 0L; var st: app.caro.core.nav.NavState? = null
        for (x in 0..1000 step 20) { st = t.update(app.caro.core.nav.Fix(time, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 20.0, 90.0)); time += 1000 }
        // 1000 m left at a steady 20 m/s (72 km/h): about 50 s, not the slower default guess.
        org.junit.Assert.assertEquals(50.0, st!!.remainingS, 8.0)
        org.junit.Assert.assertEquals(1000.0, st.remainingM, 30.0)
    }
}

class MissedTurnTests {
    @org.junit.Test
    fun costlyTurnIsAnnouncedEarlyWithTheDetour() {
        val n = 41
        val pts = (0 until n).map { if (it <= 30) Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) else Fixtures.offset(Fixtures.KL, 1500.0, (it - 30) * 50.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(30, "turn", "left", "Jalan B"), Fixtures.Step(40, "arrive", null, "Jalan B"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, setOf(30), steps), "t").single()
        val tracker = app.caro.core.nav.RouteTracker(r, null); val planner = app.caro.core.nav.AlertPlanner(r, null)
        val turn = r.maneuvers.first { it.type == app.caro.core.model.ManeuverType.TURN }
        planner.setMissedCost(turn, 8000.0)   // the other road: 8 km to the destination instead of 0.5 km
        val texts = ArrayList<String>(); var t = 0L
        for (x in 0..1400 step 20) {
            val st = tracker.update(app.caro.core.nav.Fix(t, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 14.0, 90.0)); t += 1400
            planner.alerts(st).forEach { texts += it.text }
        }
        org.junit.Assert.assertTrue(texts.toString(), texts.any { "Missing it adds about 7.5 km" in it || "Missing it adds about 7.6 km" in it })
    }
}

class HeightTests {
    @org.junit.Test
    fun barometerSeesTheClimbUpAFlyoverAndALevelRoad() {
        val up = app.caro.core.nav.HeightProfile(true)
        val flat = app.caro.core.nav.HeightProfile(true)
        val rnd = java.util.Random(4)
        for (a in 0..900 step 10) {
            val deck = when { a < 350 -> 0.0; a < 450 -> (a - 350) * 0.07; a < 650 -> 7.0; a < 750 -> 7.0 - (a - 650) * 0.07; else -> 0.0 }
            up.add(a.toDouble(), 30 + deck + rnd.nextGaussian() * 0.4)
            flat.add(a.toDouble(), 30 + rnd.nextGaussian() * 0.4)
        }
        org.junit.Assert.assertEquals(1, up.levelAfter(330.0))
        org.junit.Assert.assertEquals(0, flat.levelAfter(330.0))
        org.junit.Assert.assertTrue(up.climbedAfter(330.0))
        org.junit.Assert.assertFalse(app.caro.core.nav.HeightProfile(false).climbedAfter(330.0))
    }

    @org.junit.Test
    fun guessesCarryAProbabilityAndMainRoadsScoreHigher() {
        fun ll(n: Double, e: Double) = app.caro.core.geo.LatLng(4.6 + n / 111_320.0, 101.1 + e / 110_640.0)
        val geo = listOf(ll(-200.0, 0.0), ll(0.0, 0.0), ll(900.0, 0.0))
        val line = app.caro.core.geo.MeasuredLine(geo)
        val js = listOf((0 until 2000).map { it.toDouble() }.minBy { a -> kotlin.math.abs((line.pointAt(a).lat - 4.6) * 111_320.0) })
        val beside = listOf(ll(0.0, 0.0), ll(100.0, -15.0), ll(500.0, -15.0), ll(650.0, 0.0))
        val cross = app.caro.core.nav.RoadPiece(0, listOf(ll(200.0, -200.0), ll(200.0, 200.0)), "primary")
        fun p(cls: String) = app.caro.core.nav.RoadLevels.guess(line, 200.0, listOf(app.caro.core.nav.RoadPiece(0, beside, cls), cross,
            app.caro.core.nav.RoadPiece(0, geo, cls)), js, 0.6)!!.p
        org.junit.Assert.assertTrue("trunk ${p("trunk")} vs secondary ${p("secondary")}", p("trunk") > p("secondary"))
        org.junit.Assert.assertTrue(p("trunk") >= app.caro.core.nav.GUESS_SAY)
    }
}

class CriticalityTests {
    @org.junit.Test
    fun costlyMissRaisesTheScoreAndSaysWellDoneAfter() {
        val n = 41
        val pts = (0 until n).map { if (it <= 30) Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) else Fixtures.offset(Fixtures.KL, 1500.0, (it - 30) * 50.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(30, "turn", "left", "Jalan B"), Fixtures.Step(40, "arrive", null, "Jalan B"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, setOf(30), steps), "t").single()
        val planner = app.caro.core.nav.AlertPlanner(r, null)
        val turn = r.maneuvers.first { it.type == app.caro.core.model.ManeuverType.TURN }
        val before = planner.criticality(turn)
        planner.setMissedCost(turn, 15_000.0)
        org.junit.Assert.assertTrue(planner.criticality(turn) >= before + 19)
    }
}

class BypassTests {
    @org.junit.Test
    fun namedBypassIsConfirmed() {
        val n = 41
        val pts = (0 until n).map { Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Kajang Bypass"), Fixtures.Step(40, "arrive", null, "Kajang Bypass"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, emptySet(), steps), "t").single()
        val b = app.caro.core.route.Bypass.on(r)
        org.junit.Assert.assertTrue(b.toString(), b.firstOrNull()?.confirmed == true)
    }
}

class FreezeTests {
    @org.junit.Test
    fun carIsPickedUpAgainAfterAGpsGap() {
        val n = 81
        val pts = (0 until n).map { Fixtures.offset(Fixtures.KL, it * 50.0, 0.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"), Fixtures.Step(80, "arrive", null, "Jalan A"))
        val r = app.caro.core.osrm.OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 15.0 }, emptySet(), steps), "t").single()
        val t = app.caro.core.nav.RouteTracker(r, null)
        var time = 0L
        for (x in 0..400 step 20) { t.update(app.caro.core.nav.Fix(time, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 15.0, 90.0)); time += 1000 }
        time += 90_000   // 90 s without GPS (tunnel / app paused): the car drove on ~1.3 km
        var st: app.caro.core.nav.NavState? = null
        for (x in 1750..1850 step 15) { st = t.update(app.caro.core.nav.Fix(time, Fixtures.offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 15.0, 90.0)); time += 1000 }
        org.junit.Assert.assertEquals(1850.0, st!!.distanceAlongM, 60.0)
    }
}
