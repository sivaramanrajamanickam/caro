package app.caro.core.search

import kotlin.math.ln

/**
 * OpenStreetMap usually stores Malaysian names in full ("Sekolah Menengah Kebangsaan Malim"),
 * while people type short forms ("SMK Malim"), and sometimes the other way round.
 * This builds the alternative spellings to search for, and ranks the merged results.
 */
object MalaysianQuery {
    private val SHORT_TO_LONG = linkedMapOf(
        "smk" to "sekolah menengah kebangsaan",
        "smjk" to "sekolah menengah jenis kebangsaan",
        "sk" to "sekolah kebangsaan",
        "sjkc" to "sekolah jenis kebangsaan cina",
        "sjk(c)" to "sekolah jenis kebangsaan cina",
        "sjkt" to "sekolah jenis kebangsaan tamil",
        "sjk(t)" to "sekolah jenis kebangsaan tamil",
        "sma" to "sekolah menengah agama",
        "smka" to "sekolah menengah kebangsaan agama",
        "sra" to "sekolah rendah agama",
        "sbp" to "sekolah berasrama penuh",
        "mrsm" to "maktab rendah sains mara",
        "ipg" to "institut pendidikan guru",
        "kk" to "klinik kesihatan",
        "hosp" to "hospital",
        "ipd" to "ibu pejabat polis daerah",
        "jpj" to "jabatan pengangkutan jalan",
        "jln" to "jalan", "jl" to "jalan",
        "tmn" to "taman",
        "kg" to "kampung", "kpg" to "kampung", "kampong" to "kampung",
        "bdr" to "bandar",
        "bkt" to "bukit",
        "sg" to "sungai", "sgai" to "sungai",
        "bt" to "batu",
        "lrg" to "lorong",
        "psn" to "persiaran",
        "pej" to "pejabat",
        "mydin" to "mydin",
    )

    private fun tokens(q: String) = q.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** The query as typed first, then up to two alternatives (expanded short forms, or the short form of a long name). */
    fun variants(query: String): List<String> {
        val q = query.trim()
        if (q.length < 2) return listOf(q)
        val t = tokens(q)
        val expanded = t.joinToString(" ") { SHORT_TO_LONG[it.trimEnd('.', ',')] ?: it }
        var shortened = " ${t.joinToString(" ")} "
        for ((short, long) in SHORT_TO_LONG.entries.sortedByDescending { it.value.length }) {
            if (short.contains('(') || long == short) continue
            if (" $long " in shortened) shortened = shortened.replace(" $long ", " ${short.uppercase()} ")
        }
        return listOf(q, expanded, shortened.trim()).map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }.take(3)
    }

    /** How well a result's name matches what was typed (0..1), comparing on expanded words. */
    fun nameMatch(query: String, name: String): Double {
        fun norm(s: String) = tokens(s).map { SHORT_TO_LONG[it.trimEnd('.', ',')] ?: it }.joinToString(" ").split(' ').filter { it.isNotEmpty() }.toSet()
        val want = norm(query); val have = norm(name)
        if (want.isEmpty()) return 0.0
        return want.count { w -> have.any { it == w || (w.length >= 3 && it.startsWith(w)) } }.toDouble() / want.size
    }

    /**
     * Rank: names that contain every typed word first, then the nearest. Photon's own order breaks ties,
     * so a famous place far away no longer beats the school down the road with the same name.
     */
    fun <T> rank(query: String, items: List<T>, name: (T) -> String, distanceM: (T) -> Double?, photonOrder: (T) -> Int): List<T> =
        items.sortedBy { item ->
            val match = nameMatch(query, name(item))
            val km = (distanceM(item) ?: 300_000.0) / 1000.0
            (1.0 - match) * 6.0 + ln(1.0 + km / 5.0) + photonOrder(item) * 0.15
        }
}
