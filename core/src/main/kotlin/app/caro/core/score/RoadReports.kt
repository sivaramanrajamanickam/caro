package app.caro.core.score

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import kotlin.math.exp
import kotlin.math.min

/** What drivers can report, in the order shown on the report panel. */
enum class ReportKind(val label: String, val spoken: String) {
    JAM("Traffic jam", "Traffic jam"),
    ACCIDENT("Accident", "Accident"),
    FLOOD("Flood", "Flooding"),
    POLICE("Police", "Police"),
    SPEEDCAM("Speed camera", "Speed camera"),
    HAZARD("Hazard", "Hazard on the road"),
}

/** A live report near the route: [reports] drivers, newest [ageMin] minutes ago. Speed cameras are permanent. */
data class RoadReport(val kind: ReportKind, val position: LatLng, val ageMin: Double, val reports: Int = 1)

/** A toll plaza from OpenStreetMap. */
data class TollPlaza(val position: LatLng, val name: String)

/** A place (about 100 m) where drivers often report jams at this hour of this kind of day. */
data class JamHotspot(val position: LatLng, val reports: Int, val drivers: Int)

/**
 * Turns reports into extra minutes on each candidate route, so the ranking avoids them.
 * Reports fade with time (an accident is cleared in about an hour, a flood lasts hours), more
 * drivers reporting the same thing makes it count more, and police/speed cameras never slow the
 * route down (they're only announced). A report counts if it's within 50 m of the route; a jam
 * hotspot if it's within 100 m.
 */
object ReportPenalty {
    /** Delay (s) a fresh report usually costs, and how fast it fades (minutes). */
    private fun base(k: ReportKind): Pair<Double, Double> = when (k) {
        ReportKind.ACCIDENT -> 420.0 to 60.0
        ReportKind.JAM -> 240.0 to 40.0
        ReportKind.FLOOD -> 900.0 to 360.0
        ReportKind.HAZARD -> 90.0 to 60.0
        ReportKind.POLICE, ReportKind.SPEEDCAM -> 0.0 to 1.0
    }

    fun secondsFor(k: ReportKind, ageMin: Double, reports: Int): Double {
        val (s, fade) = base(k)
        if (s == 0.0 || ageMin > fade * 3) return 0.0
        return s * exp(-ageMin / fade) * min(2.0, 1.0 + 0.35 * (reports - 1))
    }

    fun onRoute(route: app.caro.core.geo.MeasuredLine, p: LatLng, withinM: Double): Double? =
        route.snap(p)?.takeIf { it.offsetM <= withinM }?.distanceAlongM

    fun apply(e: RouteEvaluation, reports: List<RoadReport>, hotspots: List<JamHotspot>): RouteEvaluation {
        if (reports.isEmpty() && hotspots.isEmpty()) return e
        val line = e.route.line
        var extra = 0.0
        var note: Pair<Double, String>? = null
        for (r in reports) {
            onRoute(line, r.position, 50.0) ?: continue
            val s = secondsFor(r.kind, r.ageMin, r.reports)
            if (s <= 0) continue
            extra += s
            if (note == null || s > note.first) note = s to "${r.kind.label} reported ${ago(r.ageMin)}" + (if (r.reports > 1) " (${r.reports} drivers)" else "")
        }
        // Usual jam spots for this hour: a small, capped extra per spot (the live data above wins when there is any).
        var spotS = 0.0
        for (h in hotspots) {
            onRoute(line, h.position, 100.0) ?: continue
            spotS += 25.0 * min(1.0, h.drivers / 5.0) * min(1.0, h.reports / 8.0)
        }
        spotS = min(spotS, 300.0)
        if (spotS >= 30 && note == null) note = spotS to "Often jammed around this time"
        extra = min(extra + spotS, 1800.0)
        if (extra < 1) return e
        return e.copy(predictedS = e.predictedS + extra, p10S = e.p10S + extra * 0.5, p90S = e.p90S + extra * 1.3, costS = e.costS + extra,
            reportPenaltyS = extra, reportNote = note?.second)
    }

    /** Toll plazas the route passes through (within 40 m), in order. */
    fun tollsOn(route: app.caro.core.geo.MeasuredLine, tolls: List<TollPlaza>): List<Pair<Double, TollPlaza>> =
        tolls.mapNotNull { t -> onRoute(route, t.position, 40.0)?.let { it to t } }.sortedBy { it.first }
            .fold(ArrayList<Pair<Double, TollPlaza>>()) { acc, x -> if (acc.isEmpty() || x.first - acc.last().first > 300) acc += x; acc }

    fun ago(min: Double): String = when {
        min < 1.5 -> "just now"
        min < 90 -> "${min.toInt()} min ago"
        min < 48 * 60 -> "${(min / 60).toInt()} h ago"
        else -> "earlier"
    }

    /** Reports ahead on the route within [aheadM]: (distance ahead in m, report). */
    fun ahead(route: app.caro.core.geo.MeasuredLine, alongM: Double, reports: List<RoadReport>, aheadM: Double = 1500.0): List<Pair<Double, RoadReport>> =
        reports.mapNotNull { r -> onRoute(route, r.position, 50.0)?.let { it - alongM }?.takeIf { it in 0.0..aheadM }?.let { it to r } }.sortedBy { it.first }

    @Suppress("unused") private fun dist(a: LatLng, b: LatLng) = Geo.distanceM(a, b)
}
