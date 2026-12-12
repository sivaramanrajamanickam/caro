package app.caro.core.route

/**
 * Best visiting order for a multi-stop trip, from a travel-time matrix.
 * Index 0 is the start; 1..n are the stops. Exact (Held-Karp dynamic programming) up to 12 stops,
 * nearest-neighbour + 2-opt improvement beyond that.
 */
object StopOrder {
    /** @param keepLastFixed true when the last stop in the list must stay the final destination. */
    fun optimise(m: Array<DoubleArray>, keepLastFixed: Boolean): List<Int> {
        val n = m.size - 1
        if (n <= 1) return (1..n).toList()
        if (keepLastFixed) {
            val last = n
            val free = (1 until n).toList()
            if (free.isEmpty()) return listOf(last)
            val order = solve(m, free, endAt = last)
            return order + last
        }
        return solve(m, (1..n).toList(), endAt = null)
    }

    fun cost(m: Array<DoubleArray>, order: List<Int>): Double {
        var c = 0.0; var prev = 0
        for (i in order) { c += m[prev][i]; prev = i }
        return c
    }

    private fun solve(m: Array<DoubleArray>, stops: List<Int>, endAt: Int?): List<Int> =
        if (stops.size <= 12) heldKarp(m, stops, endAt) else twoOpt(m, nearest(m, stops), endAt)

    private fun heldKarp(m: Array<DoubleArray>, stops: List<Int>, endAt: Int?): List<Int> {
        val k = stops.size
        val full = (1 shl k) - 1
        val dp = Array(1 shl k) { DoubleArray(k) { Double.POSITIVE_INFINITY } }
        val parent = Array(1 shl k) { IntArray(k) { -1 } }
        for (j in 0 until k) dp[1 shl j][j] = m[0][stops[j]]
        for (mask in 1..full) for (j in 0 until k) {
            if (mask and (1 shl j) == 0) continue
            val cur = dp[mask][j]; if (cur == Double.POSITIVE_INFINITY) continue
            for (nx in 0 until k) {
                if (mask and (1 shl nx) != 0) continue
                val nm = mask or (1 shl nx)
                val v = cur + m[stops[j]][stops[nx]]
                if (v < dp[nm][nx]) { dp[nm][nx] = v; parent[nm][nx] = j }
            }
        }
        var best = -1; var bestV = Double.POSITIVE_INFINITY
        for (j in 0 until k) {
            val v = dp[full][j] + (endAt?.let { m[stops[j]][it] } ?: 0.0)
            if (v < bestV) { bestV = v; best = j }
        }
        val out = ArrayList<Int>(); var mask = full; var j = best
        while (j >= 0) { out += stops[j]; val p = parent[mask][j]; mask = mask xor (1 shl j); j = p }
        return out.reversed()
    }

    private fun nearest(m: Array<DoubleArray>, stops: List<Int>): List<Int> {
        val left = stops.toMutableList(); val out = ArrayList<Int>(); var cur = 0
        while (left.isNotEmpty()) { val nx = left.minBy { m[cur][it] }; out += nx; left -= nx; cur = nx }
        return out
    }

    private fun twoOpt(m: Array<DoubleArray>, start: List<Int>, endAt: Int?): List<Int> {
        var best = start
        fun total(o: List<Int>) = cost(m, o) + (endAt?.let { m[o.last()][it] } ?: 0.0)
        var improved = true
        while (improved) {
            improved = false
            for (i in 0 until best.size - 1) for (j in i + 1 until best.size) {
                val cand = best.subList(0, i) + best.subList(i, j + 1).reversed() + best.subList(j + 1, best.size)
                if (total(cand) < total(best) - 1e-9) { best = cand; improved = true }
            }
        }
        return best
    }
}
