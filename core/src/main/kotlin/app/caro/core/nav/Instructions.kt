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

    /** Which side of the road to be on before this maneuver (Malaysia drives on the left). Null when it doesn't matter. */
    fun sideFor(m: Maneuver): String? {
        val mod = m.modifier ?: return null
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

    fun distance(m: Double): String = when {
        m >= 1000 -> "%.1f km".format(java.util.Locale.US, m / 1000)
        m >= 100 -> "${(m / 50).toInt() * 50} m"
        else -> "${(m / 10).toInt().coerceAtLeast(1) * 10} m"
    }
}
