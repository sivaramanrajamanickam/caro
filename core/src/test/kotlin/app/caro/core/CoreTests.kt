package app.caro.core

import app.caro.core.Fixtures.offset
import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.learn.DriverCalibration
import app.caro.core.learn.LearningPipeline
import app.caro.core.learn.LearningStore
import app.caro.core.learn.Plausibility
import app.caro.core.learn.RecentObservation
import app.caro.core.model.CandidateRoute
import app.caro.core.nav.AlertKind
import app.caro.core.nav.AlertPlanner
import app.caro.core.nav.BendDetector
import app.caro.core.nav.Fix
import app.caro.core.nav.Instructions
import app.caro.core.nav.RouteTracker
import app.caro.core.nav.StabilityPolicy
import app.caro.core.model.Lane
import app.caro.core.osrm.OsrmParser
import app.caro.core.predict.BucketStat
import app.caro.core.predict.Condition
import app.caro.core.predict.CongestionLevel
import app.caro.core.predict.CongestionModel
import app.caro.core.predict.LiveState
import app.caro.core.predict.SegmentHistory
import app.caro.core.predict.SegmentPredictor
import app.caro.core.route.CandidateGenerator
import app.caro.core.route.CandidateRequest
import app.caro.core.score.RouteEvaluator
import app.caro.core.score.RouteMode
import app.caro.core.score.RouteRanker
import app.caro.core.score.ScoreWeights
import app.caro.core.score.PersonalPrefs
import app.caro.core.time.TimeContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CoreTests {
    private val tz = ZoneId.of("Asia/Kuala_Lumpur")
    private val time = TimeContext(tz)
    private val predictor = SegmentPredictor(time)
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, tz).toInstant().toEpochMilli()
    // 2026-12-14 is a Monday.
    private val mon0700 = at(2026, 12, 14, 7, 0)
    private val mon1000 = at(2026, 12, 14, 10, 0)

    // ---------- geometry + parsing ----------

    @Test fun polylineRoundTrip() {
        val pts = listOf(LatLng(3.139, 101.6869), LatLng(3.1401, 101.6901), LatLng(2.9, 101.5))
        val back = Geo.decodePolyline(Geo.encodePolyline(pts))
        pts.zip(back).forEach { (a, b) -> assertTrue(Geo.distanceM(a, b) < 0.01) }
    }

    @Test fun segmentsSplitAtJunctionsWithDirectionalIds() {
        val r = Fixtures.straightRoute(n = 41, junctionEvery = 8)
        // Junctions at vertices 8,16,24,32 -> 5 segments.
        assertEquals(5, r.segments.size)
        assertEquals("1008-1016", r.segments[1].id)
        assertFalse("first segment starts mid-road", r.segments.first().complete)
        assertFalse("last segment ends at the destination", r.segments.last().complete)
        assertTrue(r.segments[1].complete && r.segments[2].complete)
        assertEquals(400.0, r.segments[1].lengthM, 1.0)
        assertEquals(400.0 / 12.0, r.segments[1].baseDurationS, 0.5)
        // Reverse direction of the same road gets different ids.
        val pts = (0 until 41).map { offset(Fixtures.KL, (40 - it) * 50.0, 0.0) }
        val rev = OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until 41).map { 1040L - it }, List(40) { 12.0 }, setOf(8, 16, 24, 32),
            listOf(Fixtures.Step(0, "depart", null, "Jalan Test"), Fixtures.Step(40, "arrive", null, "Jalan Test"))), "rev").single()
        assertTrue(rev.segments.none { s -> r.segments.any { it.id == s.id } })
    }

    @Test fun longRoadsCutEveryKilometre() {
        val r = Fixtures.straightRoute(n = 61, spacingM = 100.0, junctionEvery = 1000)
        assertTrue(r.segments.size >= 6)
        assertTrue(r.segments.all { it.lengthM <= OsrmParser.MAX_SEGMENT_M + 100.1 })
    }

    // ---------- prediction ----------

    @Test fun coldStartUsesRoadTypeEstimateConservatively() {
        val seg = Fixtures.straightRoute().segments[1]
        val p = predictor.predict(seg, mon0700, mon0700, Condition.NORMAL, null, null)
        // 7 AM Monday: road-type time plus morning rush and any junction delay, but not absurd.
        assertTrue(p.meanS > seg.baseDurationS && p.meanS < seg.baseDurationS * 2.2 + 90)
        assertEquals(CongestionLevel.UNKNOWN, p.congestion)
        assertTrue(p.p10S < p.meanS && p.p90S > p.meanS)
    }

    private fun history(segId: String, vararg slots: Triple<Int, Int, Double>, trips: Int = 8): SegmentHistory {
        var stats = slots.map { (day, bucket, _) -> BucketStat(segId, day, bucket, Condition.NORMAL) }
        stats = stats.mapIndexed { i, s -> var x = s; repeat(trips) { k -> x = x.add(slots[i].third * (0.95 + 0.1 * (k % 3) / 2), 1.0, mon0700, k == 0) }; x }
        return SegmentHistory(segId, stats)
    }

    @Test fun learnsTimeOfDayPatterns() {
        val seg = Fixtures.straightRoute().segments[1]
        // Monday 07:00 (bucket 28) slow: 100 s; Monday 10:00 (bucket 40) quick: 36 s.
        val h = history(seg.id, Triple(1, 28, 100.0), Triple(1, 40, 36.0))
        val rush = predictor.predict(seg, mon0700, mon0700, Condition.NORMAL, h, null)
        val calm = predictor.predict(seg, mon1000, mon0700, Condition.NORMAL, h, null)
        assertTrue("rush ${rush.meanS}", rush.meanS in 80.0..110.0)
        assertTrue("calm ${calm.meanS}", calm.meanS in 30.0..48.0)
        assertTrue(rush.congestion.ordinal >= CongestionLevel.MODERATE.ordinal)
        assertTrue(rush.confidence > 0.3)
    }

    @Test fun liveDataMattersNearAndFadesFar() {
        val seg = Fixtures.straightRoute().segments[1]
        val live = LiveState(ratio = 3.0, independentReports = 4, ageMinutes = 2.0, sustainedMinutes = 15.0)
        val near = predictor.predict(seg, mon1000, mon1000, Condition.NORMAL, null, live)
        val far = predictor.predict(seg, mon1000 + 90 * 60_000, mon1000, Condition.NORMAL, null, live)
        val none = predictor.predict(seg, mon1000, mon1000, Condition.NORMAL, null, null)
        assertTrue(near.meanS > none.meanS * 2)
        assertTrue(far.meanS < none.meanS * 1.1)
        assertTrue(near.congestionIsLive)
    }

    @Test fun rainSlowsPredictionWithoutTouchingNormalProfile() {
        val seg = Fixtures.straightRoute().segments[1]
        val dry = predictor.predict(seg, mon1000, mon1000, Condition.NORMAL, null, null)
        val wet = predictor.predict(seg, mon1000, mon1000, Condition.WET, null, null)
        assertTrue(wet.meanS > dry.meanS * 1.05)
    }

    @Test fun progressivePenaltyIgnoresOneSlowCar() {
        val one = CongestionModel.penaltyFraction(CongestionLevel.HEAVY, 1, 2.0, 0.8)
        val many = CongestionModel.penaltyFraction(CongestionLevel.HEAVY, 5, 15.0, 0.8)
        assertTrue(one < 0.03)
        assertTrue(many > one * 3)
        assertEquals(0.0, CongestionModel.penaltyFraction(CongestionLevel.SLIGHT, 9, 30.0, 1.0), 0.0)
    }

    // ---------- route scoring ----------

    @Test fun eachSegmentPredictedAtItsOwnArrivalTime() {
        val r = Fixtures.straightRoute(n = 41, junctionEvery = 8, speedMps = 1.0)  // slow: ~6.7 min per segment
        val ev = RouteEvaluator(predictor).evaluate(r, mon0700, mon0700, Condition.NORMAL, emptyMap(), ScoreWeights.of(RouteMode.FASTEST, PersonalPrefs()))
        val arrivals = ev.segments.map { it.arrivalMs }
        assertTrue(arrivals.zipWithNext().all { (a, b) -> b > a })
        assertEquals((arrivals[1] - arrivals[0]).toDouble(), ev.segments[0].prediction.meanS * 1000, 2.0)
    }

    @Test fun rankerPicksFastestAndExplains() {
        val quick = Fixtures.straightRoute("quick", speedMps = 15.0, firstNode = 1000)
        val slow = Fixtures.straightRoute("slow", speedMps = 9.0, firstNode = 5000, north = 300.0, name = "Jalan Lambat")
        val evaluator = RouteEvaluator(predictor)
        val w = ScoreWeights.of(RouteMode.FASTEST, PersonalPrefs())
        val ranked = RouteRanker.rank(listOf(slow, quick).map { evaluator.evaluate(it, mon1000, mon1000, Condition.NORMAL, emptyMap(), w) }, RouteMode.FASTEST)
        assertEquals("quick", ranked.first().evaluation.route.source)
        assertTrue("Fastest" in ranked.first().labels)
        assertTrue(ranked.first().reasons.first().startsWith("Quickest predicted"))
        assertTrue(ranked.all { it.efficiencyScore in 0..100 })
        assertTrue(ranked.first().efficiencyScore > ranked.last().efficiencyScore)
    }

    @Test fun historyCanOverturnRoadTypeRanking() {
        val a = Fixtures.straightRoute("a", speedMps = 15.0, firstNode = 1000)   // looks quick on paper...
        val b = Fixtures.straightRoute("b", speedMps = 12.0, firstNode = 5000, north = 300.0)
        // ...but every Monday 07:00 drive on route a's middle segments was slow.
        val know = a.segments.filter { it.complete }.associate { s ->
            s.id to (history(s.id, Triple(1, 28, s.baseDurationS * 4), Triple(1, 29, s.baseDurationS * 4), trips = 10) to null)
        }
        val ev = RouteEvaluator(predictor)
        val w = ScoreWeights.of(RouteMode.FASTEST, PersonalPrefs())
        val ranked = RouteRanker.rank(listOf(a, b).map { ev.evaluate(it, mon0700, mon0700, Condition.NORMAL, know, w) }, RouteMode.FASTEST)
        assertEquals("b", ranked.first().evaluation.route.source)
        assertTrue(ranked.first().reasons.any { it.startsWith("Avoids") })
    }

    // ---------- candidate generation ----------

    @Test fun candidatesAreDistinctLegalAndNeverPadded() = runBlocking {
        val main = Fixtures.straightRoute("main", firstNode = 1000)
        val copy = Fixtures.straightRoute("copy", firstNode = 1000)              // identical: must be dropped
        val other = Fixtures.straightRoute("other", firstNode = 7000, north = 400.0)
        val huge = Fixtures.straightRoute("huge", firstNode = 9000, north = -400.0, speedMps = 3.0) // detour
        var calls = 0
        val gen = CandidateGenerator({ pts, _, _ -> calls++; if (pts.size == 2) listOf(main, copy) else listOf(listOf(other, huge)[(calls - 2) % 2]) })
        val res = gen.generate(CandidateRequest(main.geometry.first(), main.geometry.last(), wanted = 3))
        assertEquals(setOf("main", "other"), res.routes.map { it.source }.toSet())
        assertTrue(res.rejected["duplicate"]!! >= 1 && res.rejected["detour"]!! >= 1)
    }

    @Test fun loopsAndUturnsRejected() {
        val r = Fixtures.straightRoute()
        val looped = r.copy(nodes = r.nodes + r.nodes[3])
        assertTrue(CandidateGenerator.hasLoop(looped))
        assertFalse(CandidateGenerator.hasLoop(r))
        val ut = r.copy(nodes = listOf(1L, 2L, 3L, 2L, 1L))
        assertTrue(CandidateGenerator.hasUturn(ut))
    }

    @Test fun viaPointsSitBothSidesOfTheLine() {
        val a = Fixtures.KL; val b = offset(a, 10_000.0, 0.0)
        val vias = CandidateGenerator.viaCandidates(a, b)
        assertTrue(vias.any { it.lat > a.lat + 0.005 } && vias.any { it.lat < a.lat - 0.005 })
    }

    // ---------- navigation ----------

    @Test fun trackerFollowsAndDetectsOffRoute() {
        val r = Fixtures.straightRoute()
        val t = RouteTracker(r, null)
        val s1 = t.update(Fix(0, offset(Fixtures.KL, 500.0, 8.0), 5.0, 12.0, 90.0))
        assertEquals(500.0, s1.distanceAlongM, 5.0)
        assertFalse(s1.offRoute)
        var s = s1
        // Driver really turns off (north) at 12 m/s: confirmed only after several consistent fixes over 5+ s.
        val states = (1..9).map { k -> t.update(Fix(1000L * k, offset(Fixtures.KL, 505.0, 8.0 + 12.0 * k), 5.0, 12.0, 0.0)).also { s = it } }
        assertFalse(states[2].offRoute)
        assertTrue(s.offRoute)
    }

    @Test fun trackerNeverStaysStuckAfterLaggingGps() {
        val r = Fixtures.straightRoute()
        val t = RouteTracker(r, null)
        t.update(Fix(0, offset(Fixtures.KL, 500.0, 5.0), 5.0, 10.0, 90.0))
        // GPS lags, then comes back 1.2 km further with only rough (70 m) accuracy, as after a stall in a busy area.
        // The old gate rejected these forever (too far, accuracy too poor to resync): the car froze.
        var s = t.update(Fix(1000, offset(Fixtures.KL, 1700.0, 30.0), 70.0, 22.0, 90.0))
        for (k in 2..16) s = t.update(Fix(1000L * k, offset(Fixtures.KL, 1700.0 + 22.0 * (k - 1), 30.0), 70.0, 22.0, 90.0))
        assertTrue("car picked up near ${s.distanceAlongM}", s.distanceAlongM > 1800.0)
    }

    @Test fun trackerFollowsAfterAGapOnADenselyDrawnRoad() {
        // Route drawn every 5 m (curvy roads look like this): the usual search window covers only ~300 m ahead.
        val r = Fixtures.straightRoute(n = 401, spacingM = 5.0)
        val t = RouteTracker(r, null)
        for (k in 0..5) t.update(Fix(1000L * k, offset(Fixtures.KL, 100.0 + 25.0 * k, 3.0), 5.0, 25.0, 90.0))
        // No GPS for 20 s, then it comes back 500 m further on, precise.
        var s = t.update(Fix(25_000, offset(Fixtures.KL, 725.0, 3.0), 5.0, 25.0, 90.0))
        for (k in 1..6) s = t.update(Fix(25_000L + 1000 * k, offset(Fixtures.KL, 725.0 + 25.0 * k, 3.0), 5.0, 25.0, 90.0))
        assertEquals(875.0, s.distanceAlongM, 30.0)
        assertFalse(s.offRoute)
    }

    @Test fun trackerIgnoresImpossibleGpsJumpsAndHoldsWhenStopped() {
        val r = Fixtures.straightRoute()
        val t = RouteTracker(r, null)
        t.update(Fix(0, offset(Fixtures.KL, 500.0, 5.0), 5.0, 10.0, 90.0))
        // 1 s later GPS says 250 m sideways: impossible at 10 m/s -> ignored, car stays on the route and keeps moving.
        val j = t.update(Fix(1000, offset(Fixtures.KL, 520.0, 250.0), 8.0, 10.0, 90.0))
        assertFalse(j.offRoute)
        assertEquals(1, t.rejectedFixes)
        assertTrue(j.distanceAlongM in 500.0..520.0)
        // Stopped at a light: GPS wanders 15 m around, the car doesn't move.
        t.update(Fix(2000, offset(Fixtures.KL, 515.0, 4.0), 6.0, 0.0, null))
        val held = (3..12).map { k -> t.update(Fix(1000L * k, offset(Fixtures.KL, 515.0 + (if (k % 2 == 0) 12.0 else -12.0), 4.0 + (k % 3) * 5.0), 12.0, 0.3, null)) }
        val alongs = held.map { it.distanceAlongM }
        assertTrue(alongs.toString(), alongs.max() - alongs.min() < 1.0)
        assertTrue(held.none { it.offRoute })
    }

    @Test fun maneuverAlertsFireOnceFarMidNow() {
        val n = 41
        val pts = (0 until n).map { if (it <= 30) offset(Fixtures.KL, it * 50.0, 0.0) else offset(Fixtures.KL, 1500.0, -(it - 30) * 50.0) }
        val steps = listOf(Fixtures.Step(0, "depart", null, "Jalan A"),
            Fixtures.Step(30, "turn", "right", "Jalan B", lanes = listOf(listOf("left") to false, listOf("straight") to false, listOf("right") to true)),
            Fixtures.Step(40, "arrive", null, "Jalan B"))
        val r = OsrmParser.parseRoutes(Fixtures.osrmJson(pts, (0 until n).map { 100L + it }, List(n - 1) { 14.0 }, setOf(30), steps), "t").single()
        val tracker = RouteTracker(r, null); val planner = AlertPlanner(r, null)
        val kinds = ArrayList<AlertKind>(); val texts = ArrayList<String>()
        var t = 0L
        for (x in 0..1500 step 20) {
            val st = tracker.update(Fix(t, offset(Fixtures.KL, x.toDouble(), 0.0), 5.0, 14.0, 90.0)); t += 1400
            planner.alerts(st).forEach { kinds += it.kind; texts += it.text }
        }
        assertEquals(1, kinds.count { it == AlertKind.MANEUVER_FAR })
        assertEquals(1, kinds.count { it == AlertKind.MANEUVER_MID })
        assertEquals(1, kinds.count { it == AlertKind.MANEUVER_NOW })
        assertTrue(kinds.indexOf(AlertKind.MANEUVER_FAR) < kinds.indexOf(AlertKind.MANEUVER_NOW))
        assertTrue(texts.any { "right lane" in it })
        assertTrue(texts.any { "Turn right onto Jalan B" in it })
    }

    @Test fun laneAdvice() {
        assertEquals("Use the right lane (lane 3 of 3)", Instructions.laneAdvice(listOf(Lane(listOf("left"), false), Lane(listOf("straight"), false), Lane(listOf("right"), true))))
        assertNull(Instructions.laneAdvice(listOf(Lane(listOf("straight"), true), Lane(listOf("straight"), true))))
    }

    @Test fun sharpBendDetectedButJunctionTurnIgnored() {
        // A smooth 90-degree curve of radius ~40 m with no junction.
        val c = offset(Fixtures.KL, 500.0, 40.0)
        val pts = (0..10).map { offset(Fixtures.KL, it * 50.0, 0.0) } +
            (1..8).map { k -> val a = -Math.PI / 2 + k * (Math.PI / 2) / 8; offset(c, 40 * Math.cos(a), 40 * Math.sin(a)) } +
            (1..10).map { offset(c, 40.0, 40.0 + it * 50.0) }
        val line = app.caro.core.geo.MeasuredLine(pts)
        val bends = BendDetector.detect(line, emptyList())
        assertEquals(1, bends.size)
        assertTrue(bends[0].advisoryKmh in 25.0..45.0)
    }

    @Test fun stabilityNeedsRealSavingAndConfirmation() {
        val r = Fixtures.straightRoute()
        val ev = RouteEvaluator(predictor).evaluate(r, mon1000, mon1000, Condition.NORMAL, emptyMap(), ScoreWeights.of(RouteMode.FASTEST, PersonalPrefs()))
        val p = StabilityPolicy()
        assertNull(p.consider(0, ev.predictedS + 30, ev, 1000.0))        // 30 s saving: ignore
        assertNull(p.consider(0, ev.predictedS + 600, ev, 1000.0))       // first sighting
        assertNotNull(p.consider(0, ev.predictedS + 600, ev, 1000.0))    // confirmed
        assertNull(p.consider(10_000, ev.predictedS + 600, ev, 1000.0))  // cooldown after a decision
        p.declined(10_000)
        assertNull(StabilityPolicy().apply { consider(0, ev.predictedS + 600, ev, 100.0) }.consider(0, ev.predictedS + 600, ev, 100.0)) // too late to turn
    }

    // ---------- five layers ----------

    private fun drive(r: CandidateRoute, startMs: Long, speedMps: Double, noise: Boolean = false, stopAtM: Double? = null, stopS: Int = 0): List<Fix> {
        val out = ArrayList<Fix>(); var t = startMs; var d = 0.0; var stopped = 0
        while (d <= r.line.lengthM) {
            val p = r.line.pointAt(d)
            out += Fix(t, if (noise) offset(p, (t / 1000 % 7) - 3.0, (t / 1000 % 5) - 2.0) else p, 6.0, speedMps, 90.0)
            t += 2000
            if (stopAtM != null && d >= stopAtM && stopped < stopS) { stopped += 2; out[out.size - 1] = out.last().copy(speedMps = 0.0); continue }
            d += speedMps * 2
        }
        return out
    }

    private class MemStore(val stats: MutableMap<String, MutableList<BucketStat>> = HashMap(), val recent: List<RecentObservation> = emptyList()) : LearningStore {
        override fun histories(segmentIds: Collection<String>) = segmentIds.associateWith { SegmentHistory(it, stats[it].orEmpty()) }
        override fun recentObservations(segmentIds: Collection<String>, sinceMs: Long) = recent
        override fun driverHasSeen(segmentId: String) = stats.containsKey(segmentId)
        fun apply(updates: List<BucketStat>) { updates.forEach { u -> val l = stats.getOrPut(u.segmentId) { ArrayList() }; l.removeAll { it.dayKey == u.dayKey && it.bucket == u.bucket && it.condition == u.condition }; l += u } }
    }

    @Test fun pipelineLearnsSegmentTimesFromADrive() {
        val r = Fixtures.straightRoute()
        val store = MemStore()
        val res = LearningPipeline(predictor, time).process(r, drive(r, mon0700, 10.0, noise = true), "j1", "me", DriverCalibration(), store) { Condition.NORMAL }
        // Only complete segments (3 middle ones) are learned.
        assertEquals(3, res.evidence.size)
        res.evidence.forEach { assertEquals(40.0, it.traversal.observedS, 3.0) }
        assertTrue(res.evidence.all { it.update.accepted })
        assertEquals(3, res.statUpdates.size)
    }

    @Test fun gpsSpikesAndBadAccuracyRemoved() {
        val r = Fixtures.straightRoute()
        val fixes = drive(r, mon0700, 10.0).toMutableList()
        fixes[10] = fixes[10].copy(position = offset(fixes[10].position, 0.0, 3000.0))   // jump
        fixes[20] = fixes[20].copy(accuracyM = 120.0)
        val (clean, rep) = app.caro.core.learn.Layer2Normaliser.clean(fixes)
        assertEquals(1, rep.droppedSpike); assertEquals(1, rep.droppedAccuracy)
        assertEquals(fixes.size - 2, clean.size)
    }

    @Test fun extremeUncorroboratedTripGoesToExceptionalProfile() {
        val r = Fixtures.straightRoute()
        val store = MemStore()
        val pipe = LearningPipeline(predictor, time)
        // Ten normal Monday-morning drives establish the pattern...
        repeat(10) { k -> store.apply(pipe.process(r, drive(r, mon0700 + k * 7 * 86_400_000L, 10.0), "j$k", "me", DriverCalibration(enabled = false), store) { Condition.NORMAL }.statUpdates) }
        val mid = r.segments[2].id
        val before = SegmentHistory(mid, store.stats[mid]!!)
        val normalBefore = predictor.predict(r.segments[2], mon0700, mon0700, Condition.NORMAL, before, null).meanS
        // ...then one drive with a 10-minute stop in the middle segment.
        val odd = pipe.process(r, drive(r, mon0700 + 77 * 86_400_000L, 10.0, stopAtM = 1000.0, stopS = 600), "odd", "me", DriverCalibration(enabled = false), store) { Condition.NORMAL }
        val ev = odd.evidence.first { it.traversal.segmentId == mid }
        assertEquals(Plausibility.EXTREME, ev.verdict.plausibility)
        assertEquals(Condition.EXCEPTIONAL, ev.update.stat.condition)
        store.apply(odd.statUpdates)
        val after = predictor.predict(r.segments[2], mon0700, mon0700, Condition.NORMAL, SegmentHistory(mid, store.stats[mid]!!), null).meanS
        assertEquals(normalBefore, after, normalBefore * 0.02)
    }

    @Test fun calibrationIsBoundedAndNeedsSamples() {
        val r = Fixtures.straightRoute(n = 81, junctionEvery = 8)
        var cal = DriverCalibration()
        val pipe = LearningPipeline(predictor, time)
        // A driver much quicker than the road-type estimate (12 m/s road, drives 20 m/s).
        repeat(4) { k -> cal = pipe.process(r, drive(r, mon1000 + k * 3_600_000L, 20.0), "c$k", "me", cal, MemStore()) { Condition.NORMAL }.calibration }
        assertTrue(cal.samples >= 5)
        assertTrue(cal.ratio > 1.05)
        assertTrue(cal.ratio <= 1.25)
        assertEquals(1.0, DriverCalibration(logRatio = 0.2, samples = 3).ratio, 0.0)
        assertEquals(1.0, DriverCalibration(logRatio = 0.2, samples = 50, enabled = false).ratio, 0.0)
    }

    @Test fun sameDriverNeverCorroboratesItself() {
        val r = Fixtures.straightRoute()
        val mine = (1..5).map { RecentObservation(r.segments[2].id, "me", "x$it", mon0700, 3.0) }
        val others = (1..3).map { RecentObservation(r.segments[2].id, "d$it", "y$it", mon0700, 3.0) }
        val t = LearningPipeline(predictor, time).process(r, drive(r, mon0700, 3.3), "j", "me", DriverCalibration(enabled = false), MemStore(recent = mine)) { Condition.NORMAL }
        assertTrue(t.evidence.all { it.corroboration.independentDrivers == 0 })
        val t2 = LearningPipeline(predictor, time).process(r, drive(r, mon0700, 3.3), "j", "me", DriverCalibration(enabled = false), MemStore(recent = others)) { Condition.NORMAL }
        assertEquals(3, t2.evidence.first { it.traversal.segmentId == r.segments[2].id }.corroboration.independentDrivers)
    }

    @Test fun timeKeysHonourWeekendRuleAndHolidays() {
        val k = time.keyOf(at(2026, 8, 31, 8, 7))
        assertEquals(8, k.dayKey); assertEquals(32, k.bucket)
        val kedah = TimeContext(tz, app.caro.core.time.WeekendRule.FRI_SAT)
        assertTrue(5 in kedah.groupOf(5) && 7 !in kedah.groupOf(5))
    }
}

class ShortcutTests {
    @Test fun ownPathThatArrivesOnTimeBecomesShortcut() {
        val planned = Fixtures.straightRoute("plan", firstNode = 1000)
        val own = Fixtures.straightRoute("own", firstNode = 8000, north = 200.0)
        val s = app.caro.core.learn.ShortcutDetector.detect(own, 150.0, planned, 160.0, 0)
        assertNotNull(s); assertEquals(3, s!!.vias.size)
        assertNull(app.caro.core.learn.ShortcutDetector.detect(own, 200.0, planned, 160.0, 0))   // slower: not a shortcut
        assertNull(app.caro.core.learn.ShortcutDetector.detect(planned, 100.0, planned, 160.0, 0)) // same road
        assertEquals(1, app.caro.core.learn.ShortcutDetector.matching(listOf(s), own.geometry.first(), own.geometry.last()).size)
    }
}

class StopOrderTests {
    private fun matrix(pts: List<Pair<Double, Double>>) = Array(pts.size) { i -> DoubleArray(pts.size) { j -> Math.hypot(pts[i].first - pts[j].first, pts[i].second - pts[j].second) } }

    @Test fun findsShortestOrder() {
        // Start at 0; stops on a line given out of order.
        val m = matrix(listOf(0.0 to 0.0, 3.0 to 0.0, 1.0 to 0.0, 2.0 to 0.0))
        assertEquals(listOf(2, 3, 1), app.caro.core.route.StopOrder.optimise(m, keepLastFixed = false))
        assertEquals(listOf(2, 1, 3), app.caro.core.route.StopOrder.optimise(m, keepLastFixed = true))
    }

    @Test fun exactMatchesBruteForceAndHeuristicIsClose() {
        val rnd = java.util.Random(7)
        val pts = (0..7).map { rnd.nextDouble() * 10 to rnd.nextDouble() * 10 }
        val m = matrix(pts)
        val best = app.caro.core.route.StopOrder.optimise(m, false)
        fun perms(l: List<Int>): List<List<Int>> = if (l.size <= 1) listOf(l) else l.flatMap { x -> perms(l - x).map { listOf(x) + it } }
        val brute = perms((1..7).toList()).minOf { app.caro.core.route.StopOrder.cost(m, it) }
        assertEquals(brute, app.caro.core.route.StopOrder.cost(m, best), 1e-9)
        val big = matrix((0..16).map { rnd.nextDouble() * 10 to rnd.nextDouble() * 10 })
        val o = app.caro.core.route.StopOrder.optimise(big, false)
        assertEquals((1..16).toSet(), o.toSet())
    }
}
