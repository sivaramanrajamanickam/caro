package app.caro.core.learn

import app.caro.core.geo.LatLng
import app.caro.core.model.CandidateRoute
import app.caro.core.route.CandidateGenerator
import kotlin.math.floor

/** ~500 m grid cell, so "home to work" matches even if the exact start point differs a little. */
data class Cell(val x: Int, val y: Int) {
    companion object {
        const val SIZE_DEG = 0.0045
        fun of(p: LatLng) = Cell(floor(p.lon / SIZE_DEG).toInt(), floor(p.lat / SIZE_DEG).toInt())
    }
    fun near(o: Cell) = Math.abs(x - o.x) <= 1 && Math.abs(y - o.y) <= 1
}

data class Shortcut(
    val origin: Cell,
    val destination: Cell,
    val vias: List<LatLng>,
    val actualS: Double,
    val plannedPredictedS: Double,
    val trips: Int,
    val lastUsedMs: Long,
)

object ShortcutDetector {
    /**
     * A driver's own path counts as a shortcut when it differs from CARO's suggestion and arrived
     * no later than CARO predicted for its own route (3% tolerance for "about the same").
     */
    fun detect(actual: CandidateRoute, actualS: Double, planned: CandidateRoute?, plannedPredictedS: Double?, nowMs: Long): Shortcut? {
        if (planned == null || plannedPredictedS == null) return null
        if (actualS > plannedPredictedS * 1.03) return null
        if (CandidateGenerator.overlap(actual, planned) > 0.8) return null
        if (actual.distanceM < 1000) return null
        return Shortcut(Cell.of(actual.geometry.first()), Cell.of(actual.geometry.last()), viasOf(actual), actualS, plannedPredictedS, 1, nowMs)
    }

    /** 3 points at 25/50/75% of the path pin the router to the same corridor. */
    fun viasOf(r: CandidateRoute): List<LatLng> = listOf(0.25, 0.5, 0.75).map { r.line.pointAt(r.line.lengthM * it) }

    fun matching(all: List<Shortcut>, origin: LatLng, destination: LatLng): List<Shortcut> {
        val o = Cell.of(origin); val d = Cell.of(destination)
        return all.filter { it.origin.near(o) && it.destination.near(d) }.sortedByDescending { it.trips }
    }
}
