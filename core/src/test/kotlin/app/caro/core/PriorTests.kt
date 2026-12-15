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
