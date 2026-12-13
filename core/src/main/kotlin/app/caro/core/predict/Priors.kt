package app.caro.core.predict

import app.caro.core.learn.DrivingProfile
import app.caro.core.model.RoadSegment
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Starting estimates for roads CARO has no drive history on yet. Everything here is a prior:
 * as soon as a segment has its own measured times, those take over (see SegmentPredictor).
 * The numbers are deliberately simple and easy to tune.
 */
enum class RoadKind { EXPRESSWAY, ARTERIAL, COLLECTOR, LOCAL }

fun RoadSegment.kind(): RoadKind = when {
    "motorway" in classes || baseSpeedKmh >= 80 -> RoadKind.EXPRESSWAY
    baseSpeedKmh >= 50 -> RoadKind.ARTERIAL
    baseSpeedKmh >= 30 -> RoadKind.COLLECTOR
    else -> RoadKind.LOCAL
}

/** Typical Peninsular Malaysia peaks: weekday 7-9:30 AM and 5-8 PM, a small Friday-noon and weekend-midday bump. */
object RushHour {
    private fun bump(hour: Double, centre: Double, width: Double) = exp(-((hour - centre) * (hour - centre)) / (2 * width * width))

    /** Multiplier on free-flow driving time (1.0 = no rush). */
    fun factor(kind: RoadKind, dayKey: Int, bucket: Int, workday: Boolean): Double {
        val h = bucket / 4.0 + 0.125
        val (am, pm, midday) = when (kind) {
            RoadKind.EXPRESSWAY -> Triple(0.35, 0.45, 0.08)
            RoadKind.ARTERIAL -> Triple(0.45, 0.55, 0.12)
            RoadKind.COLLECTOR -> Triple(0.30, 0.35, 0.10)
            RoadKind.LOCAL -> Triple(0.12, 0.15, 0.05)
        }
        val extra = if (workday) {
            am * bump(h, 7.9, 0.7) + pm * bump(h, 18.3, 0.9) +
                (if (dayKey == 5) midday * bump(h, 13.2, 0.8) else 0.0)   // Friday prayers / lunch
        } else {
            midday * bump(h, 13.0, 2.5) + 0.5 * midday * bump(h, 19.5, 1.2)
        }
        return 1.0 + extra
    }
}

data class JunctionDelay(val expectedS: Double, val signalProbability: Double, val stopProbability: Double)

/**
 * Expected time lost at the junction where a segment ends: waiting at a light (if there probably is one),
 * giving way when turning across traffic, and the slowing down / speeding up for a stop.
 * Malaysia drives on the left, so a RIGHT turn crosses oncoming traffic and waits longest.
 */
object JunctionModel {
    fun at(seg: RoadSegment, rush: Double, driver: DrivingProfile): JunctionDelay {
        if (seg.endArms < 3) return JunctionDelay(0.0, 0.0, 0.0)
        val kind = seg.kind()
        val big = seg.endLanes >= 3
        // Chance this junction has traffic lights.
        var pSignal = when (kind) {
            RoadKind.EXPRESSWAY -> 0.0             // interchanges, no lights
            RoadKind.ARTERIAL -> if (seg.endArms >= 4) 0.75 else 0.40
            RoadKind.COLLECTOR -> if (seg.endArms >= 4) 0.50 else 0.20
            RoadKind.LOCAL -> if (seg.endArms >= 4) 0.20 else 0.05
        }
        if (big && kind != RoadKind.EXPRESSWAY) pSignal = min(0.9, pSignal + 0.15)

        val turn = seg.endTurnDeg
        val rightAcross = turn > 45 && turn < 160
        val uTurn = abs(turn) >= 160
        val leftTurn = turn < -45

        // Signal: cycle about 120 s (150 s on big junctions); red share depends on the movement.
        val cycle = if (big) 150.0 else 120.0
        val redShare = when { uTurn -> 0.8; rightAcross -> 0.72; leftTurn -> 0.45; else -> 0.55 }
        // Random arrival: P(stop) = red share, mean wait = red^2 / (2 * cycle). Peak queues add up to ~1.8x.
        val queue = 1.0 + 0.8 * (rush - 1.0) / 0.55
        val signalWait = redShare * redShare * cycle / 2 * queue
        val pStopSignal = min(0.95, redShare * (0.85 + 0.15 * queue))

        // No light: give way. Right turn across traffic waits for a gap; straight/left mostly slow down.
        val giveWay = when { uTurn -> 14.0; rightAcross -> 9.0; leftTurn -> 3.0; else -> 2.0 } * (1.0 + 0.6 * (rush - 1.0) / 0.55)
        val pStopGiveWay = when { uTurn || rightAcross -> 0.6; leftTurn -> 0.3; else -> 0.1 }

        val approachMps = max(5.0, seg.baseSpeedKmh / 3.6)
        val stopLoss = driver.stopLossS(approachMps)
        val pStop = pSignal * pStopSignal + (1 - pSignal) * pStopGiveWay
        val expected = pSignal * signalWait + (1 - pSignal) * giveWay + pStop * stopLoss
        return JunctionDelay(expected, pSignal, pStop)
    }
}
