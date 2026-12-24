package app.caro.core.nav

import app.caro.core.model.Lane
import app.caro.core.model.Maneuver
import app.caro.core.model.ManeuverType

object Instructions {
    private fun ordinal(n: Int) = when (n) { 1 -> "1st"; 2 -> "2nd"; 3 -> "3rd"; else -> "${n}th" }

    private fun road(m: Maneuver): String {
        val name = m.roadName.ifBlank { m.roadRef.orEmpty() }
        return if (name.isBlank()) "" else " onto $name"
    }

    private fun towards(m: Maneuver) = m.destinations?.takeIf { it.isNotBlank() }?.let { " towards ${it.substringBefore(",")}" }.orEmpty()

    fun text(m: Maneuver): String {
        val mod = m.modifier ?: "straight"
        return when (m.type) {
            ManeuverType.DEPART -> "Head ${compass(m.bearingAfter)}${if (m.roadName.isNotBlank()) " on ${m.roadName}" else ""}"
            ManeuverType.ARRIVE -> when (mod) {
                "left", "slight left", "sharp left" -> "Arrive: destination on the left"
                "right", "slight right", "sharp right" -> "Arrive: destination on the right"
                else -> "Arrive at your destination"
            }
            ManeuverType.ROUNDABOUT, ManeuverType.ROTARY ->
                if (m.exit != null) "At the roundabout, take the ${ordinal(m.exit)} exit${road(m)}" else "Enter the roundabout${road(m)}"
            ManeuverType.EXIT_ROUNDABOUT, ManeuverType.EXIT_ROTARY -> "Exit the roundabout${road(m)}"
            ManeuverType.FORK -> "Keep ${side(mod)} at the fork${road(m)}${towards(m)}"
            ManeuverType.OFF_RAMP -> "Take the exit on the ${side(mod)}${road(m)}${towards(m)}"
            ManeuverType.ON_RAMP -> "Take the ramp on the ${side(mod)}${road(m)}${towards(m)}"
            ManeuverType.MERGE -> "Merge ${side(mod)}${road(m)}"
            ManeuverType.END_OF_ROAD -> "At the end of the road, turn ${side(mod)}${road(m)}"
            ManeuverType.NEW_NAME, ManeuverType.CONTINUE -> if (mod == "straight") "Continue straight${road(m)}" else "Continue ${mod}${road(m)}"
            else -> when (mod) {
                "uturn" -> "Make a U-turn${road(m)}"
                "straight" -> "Go straight${road(m)}"
                else -> "Turn $mod${road(m)}"
            }
        }
    }

    private fun side(mod: String) = when {
        "left" in mod -> "left"
        "right" in mod -> "right"
        else -> "straight"
    }

    fun compass(b: Int): String = listOf("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")[((b + 22) % 360) / 45]

    /**
     * Lane advice from OpenStreetMap turn:lanes data. Returns null when the map has no lane data
     * or every lane works (no need to change lanes).
     */
    fun laneAdvice(lanes: List<Lane>): String? {
        if (lanes.isEmpty()) return null
        val valid = lanes.indices.filter { lanes[it].valid }
        if (valid.isEmpty() || valid.size == lanes.size) return null
        val n = lanes.size
        val first = valid.first() + 1; val last = valid.last() + 1
        val where = when {
            last <= n / 2.0 -> "left"
            first > n / 2.0 -> "right"
            else -> "middle"
        }
        val which = if (first == last) "lane $first of $n" else "lanes $first-$last of $n"
        return "Use the $where ${if (first == last) "lane" else "lanes"} ($which)"
    }

    /**
     * Which side of the road to be on before this maneuver (Malaysia drives on the left). Null when it doesn't matter.
     * A "slight" bend where the road simply carries on (turn/continue/new name) needs no lane change: it used to say
     * "keep right" all the time on curving Malaysian roads.
     */
    fun sideFor(m: Maneuver): String? {
        val mod = m.modifier ?: return null
        if ("slight" in mod && m.type in setOf(ManeuverType.TURN, ManeuverType.CONTINUE, ManeuverType.NEW_NAME, ManeuverType.MERGE,
                ManeuverType.ON_RAMP, ManeuverType.USE_LANE, ManeuverType.OTHER) && m.lanes.isEmpty()) return null
        return when (m.type) {
            ManeuverType.ARRIVE, ManeuverType.DEPART, ManeuverType.NOTIFICATION, ManeuverType.EXIT_ROUNDABOUT, ManeuverType.EXIT_ROTARY -> null
            ManeuverType.ROUNDABOUT, ManeuverType.ROTARY -> when {   // early exits from the left lane, later exits from the right
                m.exit == null -> null
                m.exit <= 1 -> "left"
                m.exit >= 3 -> "right"
                else -> null
            }
            else -> when {
                mod == "uturn" -> "right"
                "left" in mod -> "left"
                "right" in mod -> "right"
                else -> null
            }
        }
    }

    /**
     * Lane plan for maneuver [i], looking at the one after it too: when the next turn comes soon after (within ~400 m,
     * more at speed), the lanes on that side are the ones to be in, so there's no last-second dash across the road.
     */
    data class LanePlan(
        val side: String?,            // "left" / "right" / null: where to be for this maneuver
        val lanes: List<Lane>,        // lanes to draw (from the map, or estimated on wide roads), preferred ones marked
        val thenSide: String?,        // side for the maneuver right after, when it comes soon
        val thenInM: Double?,         // how soon after this one
    )

    fun planLanes(ms: List<Maneuver>, i: Int, speedMps: Double = 15.0, laneCount: Int = 0): LanePlan? {
        val m = ms.getOrNull(i) ?: return null
        if (m.type == ManeuverType.ARRIVE || m.type == ManeuverType.DEPART) return null
        val next = ms.getOrNull(i + 1)?.takeIf { it.type != ManeuverType.ARRIVE }
        val gap = next?.let { it.distanceAlongM - m.distanceAlongM }
        val soon = gap != null && gap <= maxOf(400.0, speedMps * 18)
        val thenSide = if (soon) next?.let { sideFor(it) } else null
        val side = sideFor(m)
        if (m.lanes.isNotEmpty()) {
            val valid = m.lanes.indices.filter { m.lanes[it].valid }
            if (valid.isEmpty()) return null
            // Of the lanes that work for this maneuver, the ones nearest the side needed next.
            val want = thenSide ?: side
            val pick = when {
                valid.size == 1 -> valid
                want == "left" -> valid.take((valid.size + 1) / 2)
                want == "right" -> valid.takeLast((valid.size + 1) / 2)
                else -> valid
            }
            val lanes = m.lanes.mapIndexed { k, l -> l.copy(preferred = k in pick && pick.size < m.lanes.size) }
            val where = when {
                pick.last() + 1 <= m.lanes.size / 2.0 -> "left"
                pick.first() + 1 > m.lanes.size / 2.0 -> "right"
                else -> null
            }
            return LanePlan(where, lanes, thenSide, gap?.takeIf { soon })
        }
        // No lane data: on wide roads, estimate the lanes from the lane count and mark the side to be in.
        val want = side ?: thenSide ?: return null
        val n = laneCount.coerceIn(0, 6)
        val lanes = if (n >= 2) List(n) { k ->
            val good = if (want == "left") k < (n + 1) / 2 else k >= n / 2
            val pref = if (want == "left") k == 0 || (n >= 4 && k == 1) else k == n - 1 || (n >= 4 && k == n - 2)
            Lane(listOf(if (good && side != null) (m.modifier ?: "straight") else "straight"), good, pref)
        } else emptyList()
        return LanePlan(side ?: thenSide, lanes, thenSide.takeIf { it != side }, gap?.takeIf { soon })
    }

    /** Spoken lane advice from a plan, e.g. "Use the left lanes (1-2 of 4), the left turn comes 150 m after". */
    fun planAdvice(p: LanePlan): String? {
        val lanes = p.lanes
        val pref = lanes.indices.filter { lanes[it].preferred }
        val base = when {
            pref.isNotEmpty() && lanes.any { !it.valid || !it.preferred } -> {
                val a = pref.first() + 1; val b = pref.last() + 1; val n = lanes.size
                val where = p.side ?: "middle"
                "Use the $where ${if (a == b) "lane" else "lanes"} (${if (a == b) "lane $a" else "lanes $a-$b"} of $n)"
            }
            p.side != null -> "Keep ${p.side}"
            else -> return null
        }
        val then = if (p.thenSide != null && p.thenInM != null) ", the ${p.thenSide} turn comes ${distance(p.thenInM)} after" else ""
        return base + then
    }

    fun distance(m: Double): String = when {
        m >= 1000 -> "%.1f km".format(java.util.Locale.US, m / 1000)
        m >= 100 -> "${(m / 50).toInt() * 50} m"
        else -> "${(m / 10).toInt().coerceAtLeast(1) * 10} m"
    }
}
