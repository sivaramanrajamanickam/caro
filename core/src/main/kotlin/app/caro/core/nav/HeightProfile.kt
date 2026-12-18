package app.caro.core.nav

/**
 * Height along the route from the phone itself: the air-pressure sensor (barometer) measures height changes to
 * about half a metre, so going up a flyover (5-8 m) is clear. Without a barometer, GPS height is used with
 * stricter limits (it wanders by several metres). This is the real "3D" check that map data can't give: satellite
 * terrain data only knows the ground, not the flyover deck.
 */
class HeightProfile(val fromBarometer: Boolean) {
    private val along = ArrayList<Double>()
    private val height = ArrayList<Double>()

    /** Minimum climb (m) that counts as going up a flyover, and the most that still counts as level. */
    val minRise get() = if (fromBarometer) 4.0 else 8.0
    val flat get() = if (fromBarometer) 1.5 else 3.0

    fun add(alongM: Double, heightM: Double) {
        if (along.isNotEmpty() && alongM < along.last() - 5) return   // only forward progress
        along += alongM; height += heightM
        if (along.size > 4000) { along.subList(0, 1000).clear(); height.subList(0, 1000).clear() }
    }

    private fun median(v: List<Double>) = v.sorted().let { it[it.size / 2] }

    /** (largest rise, largest drop) from the level just before [atM] over the next [aheadM] metres, or null if too few readings. */
    fun change(atM: Double, aheadM: Double = 450.0): Pair<Double, Double>? {
        val before = along.indices.filter { along[it] in (atM - 120)..(atM - 10) }.map { height[it] }
        val after = along.indices.filter { along[it] in (atM + 40)..(atM + aheadM) }.map { height[it] }
        if (before.size < 4 || after.size < 6) return null
        val base = median(before)
        // Median of 3 neighbours, so one noisy reading can't fake a flyover.
        val smooth = after.indices.map { i -> median(after.subList(maxOf(0, i - 1), minOf(after.size, i + 2))) - base }
        return smooth.max() to smooth.min()
    }

    /** What the driver actually did after [atM]: 1 went up, -1 went down (underpass), 0 stayed level, null unsure. */
    fun levelAfter(atM: Double): Int? {
        val (rise, drop) = change(atM) ?: return null
        return when {
            rise >= minRise && rise > -drop -> 1
            drop <= -minRise && -drop > rise -> -1
            rise < flat && drop > -flat -> 0
            else -> null
        }
    }

    /** Climbing right now after [atM] (for "you went up the flyover by mistake"): only trusted from a barometer. */
    fun climbedAfter(atM: Double, withinM: Double = 300.0): Boolean =
        fromBarometer && (change(atM, withinM)?.first ?: 0.0) >= minRise
}
