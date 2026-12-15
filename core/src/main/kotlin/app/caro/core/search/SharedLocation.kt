package app.caro.core.search

import app.caro.core.geo.LatLng
import java.net.URLDecoder

/**
 * Understands a place shared into CARO from Google Maps, Waze, a browser or a chat:
 * geo: links, map URLs with coordinates, plain "3.1390, 101.6869" text, or just a name/address.
 */
data class SharedPlace(val position: LatLng?, val name: String?, val address: String?, val shortLink: String?)

object SharedLocation {
    private val NUM = "(-?\\d{1,3}\\.\\d{3,})"
    private val PAIR = Regex("$NUM\\s*,\\s*$NUM")
    private val GOOGLE_3D4D = Regex("!3d$NUM!4d$NUM")
    private val AT = Regex("@$NUM,$NUM")
    private val URL = Regex("https?://\\S+")
    private val SHORT = Regex("https?://(maps\\.app\\.goo\\.gl|goo\\.gl/maps|g\\.co/kgs|waze\\.com/ul)\\S*", RegexOption.IGNORE_CASE)

    private fun ok(lat: Double, lon: Double) = lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

    private fun decode(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    /** Coordinates from a URL or text. A Google place pin (!3d..!4d..) beats the map view centre (@..). */
    fun coordinates(text: String): LatLng? {
        val t = decode(text)
        GOOGLE_3D4D.find(t)?.let { m -> val la = m.groupValues[1].toDouble(); val lo = m.groupValues[2].toDouble(); if (ok(la, lo)) return LatLng(la, lo) }
        Regex("geo:$NUM,$NUM").find(t)?.let { m -> val la = m.groupValues[1].toDouble(); val lo = m.groupValues[2].toDouble(); if (ok(la, lo)) return LatLng(la, lo) }
        Regex("[?&](?:q|query|ll|destination|daddr|center)=$NUM,$NUM").find(t)?.let { m ->
            val la = m.groupValues[1].toDouble(); val lo = m.groupValues[2].toDouble(); if (ok(la, lo)) return LatLng(la, lo) }
        // Google: /maps/search/3.1390,+101.6869 or /maps/dir/.../3.1,101.6
        Regex("/maps/(?:search|dir)/(?:[^?]*/)?$NUM,[+\\s]*$NUM").find(t)?.let { m ->
            val la = m.groupValues[1].toDouble(); val lo = m.groupValues[2].toDouble(); if (ok(la, lo)) return LatLng(la, lo) }
        AT.find(t)?.let { m -> val la = m.groupValues[1].toDouble(); val lo = m.groupValues[2].toDouble(); if (ok(la, lo)) return LatLng(la, lo) }
        // Plain text like "3.1390, 101.6869" (not inside a URL)
        PAIR.find(URL.replace(t, " "))?.let { m -> val la = m.groupValues[1].toDouble(); val lo = m.groupValues[2].toDouble(); if (ok(la, lo)) return LatLng(la, lo) }
        return null
    }

    /** Place name from a Google Maps URL (/maps/place/<name>/...) or geo:0,0?q=<name>. */
    fun nameFromUrl(t: String): String? {
        Regex("/maps/place/([^/@?]+)").find(t)?.let { return decode(it.groupValues[1]).replace('+', ' ').trim().takeIf { n -> n.isNotEmpty() && coordinates(n) == null } }
        Regex("geo:[^?]*\\?q=([^&(]+)(?:\\(([^)]+)\\))?").find(t)?.let { m ->
            val label = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
            return decode(label ?: m.groupValues[1]).replace('+', ' ').trim().takeIf { n -> n.isNotEmpty() && coordinates(n) == null }
        }
        Regex("[?&](?:q|query|destination|daddr)=([^&]+)").find(t)?.let { return decode(it.groupValues[1]).replace('+', ' ').trim().takeIf { n -> coordinates(n) == null } }
        return null
    }

    fun parse(shared: String): SharedPlace {
        val text = shared.trim()
        val urls = URL.findAll(text).map { it.value }.toList()
        val pos = coordinates(text)
        val urlName = urls.firstNotNullOfOrNull { nameFromUrl(it) } ?: nameFromUrl(text)
        // Text around the link (Google Maps shares "Name\nAddress\nhttps://maps.app.goo.gl/..").
        val lines = URL.replace(text, "").lines().map { it.trim().trim(',', '-', '·') }.filter { it.isNotEmpty() && coordinates(it) == null }
        val name = urlName ?: lines.firstOrNull()
        val address = lines.drop(if (urlName == null) 1 else 0).joinToString(", ").ifBlank { null }
        val short = if (pos == null) urls.firstOrNull { SHORT.matches(it) } else null
        return SharedPlace(pos, name, address, short)
    }
}
