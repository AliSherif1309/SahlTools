package com.sahl.tools

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Pure-Kotlin location parser and map-app link generator.
 * Converts Google Search share links (`share.google/...`), Google Maps URLs,
 * Waze/Apple/OSM/HERE/geo: links, or raw coordinates into ready-to-use links
 * for Google Maps, Waze, Organic Maps, OsmAnd, Apple Maps, OpenStreetMap,
 * HERE WeGo, Yandex Maps, and universal `geo:` URIs.
 */
object MapLinkConverter {

    enum class MapApp(
        val id: String,
        val displayName: String,
        val packages: List<String> = emptyList()
    ) {
        GOOGLE_MAPS("gmaps", "Google Maps", listOf("com.google.android.apps.maps")),
        WAZE("waze", "Waze", listOf("com.waze")),
        ORGANIC_MAPS("organic", "Organic Maps", listOf("app.organicmaps")),
        OSMAND("osmand", "OsmAnd", listOf("net.osmand.plus", "net.osmand")),
        APPLE_MAPS("apple", "Apple Maps"),
        OPENSTREETMAP("osm", "OpenStreetMap"),
        HERE_WEGO("here", "HERE WeGo", listOf("com.here.app.maps")),
        YANDEX_MAPS("yandex", "Yandex Maps", listOf("ru.yandex.yandexmaps", "ru.yandex.yandexnavi")),
        GEO_URI("geo", "Universal Geo (geo:)")
    }

    data class MapLocation(
        val lat: Double? = null,
        val lng: Double? = null,
        val query: String? = null,
        val sourceUrl: String = "",
        val resolvedUrl: String = "",
        val cid: String? = null,
        val matchedAddress: String? = null,
        val countryHint: String? = null,
        val coordsEstimated: Boolean = false
    ) {
        val hasCoords: Boolean get() = lat != null && lng != null

        val coordsText: String?
            get() = if (lat != null && lng != null) "${formatCoord(lat)}, ${formatCoord(lng)}" else null

        val displayLabel: String
            get() = when {
                !query.isNullOrBlank() -> query
                coordsText != null -> coordsText!!
                else -> resolvedUrl.ifBlank { sourceUrl }
            }
    }

    data class MapLink(
        val app: MapApp,
        val url: String,
        val openUri: String = url
    )

    private val urlRegex = Regex("(https?://|www\\.)[^\\s<>\"']+", RegexOption.IGNORE_CASE)
    private val geoRegex = Regex("geo:(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)(?:[^\\s]*)", RegexOption.IGNORE_CASE)
    private val rawCoordsRegex = Regex("^\\s*(-?\\d{1,2}(?:\\.\\d+)?)\\s*[,\\s]\\s*(-?\\d{1,3}(?:\\.\\d+)?)\\s*$")
    private val embeddedCoordsRegex = Regex("(-?\\d{1,2}\\.\\d{3,})\\s*,\\s*(-?\\d{1,3}\\.\\d{3,})")

    private val pin3d4dRegex = Regex("!3d(-?\\d+(?:\\.\\d+)?)!4d(-?\\d+(?:\\.\\d+)?)")
    private val atCoordsRegex = Regex("@(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)")
    private val gmapsPlaceRegex = Regex("/maps/place/([^/@?#]+)")
    private val gmapsSearchPathRegex = Regex("/maps/search/([^/@?#]+)")
    private val osmHashRegex = Regex("#map=\\d+/(-?\\d+(?:\\.\\d+)?)/(-?\\d+(?:\\.\\d+)?)")
    private val osmandHashRegex = Regex("#\\d+/(-?\\d+(?:\\.\\d+)?)/(-?\\d+(?:\\.\\d+)?)")
    private val herePathRegex = Regex("/l/(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)(?:,([^/?#]+))?")
    private val geoLabelRegex = Regex("\\(([^)]+)\\)")

    /** True if the URL looks like a location/map/share.google link. */
    fun isMapUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.startsWith("geo:", ignoreCase = true)) return true
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val host = (uri.host ?: return false).lowercase(Locale.US).removePrefix("www.")
        val path = (uri.rawPath ?: "").lowercase(Locale.US)
        return host == "share.google" ||
            host == "maps.app.goo.gl" ||
            (host == "goo.gl" && path.startsWith("/maps")) ||
            host == "maps.google.com" ||
            host.matches(Regex("^maps\\.google\\.[a-z]{2,3}(\\.[a-z]{2})?$")) ||
            ((host == "google.com" || host.matches(Regex("^google\\.[a-z]{2,3}(\\.[a-z]{2})?$"))) && path.startsWith("/maps")) ||
            host == "waze.com" || host == "ul.waze.com" ||
            host == "maps.apple.com" ||
            host == "openstreetmap.org" || host == "osm.org" ||
            host == "omaps.app" || host == "ge0.me" ||
            host == "osmand.net" ||
            host == "share.here.com" || host == "wego.here.com" ||
            (host.matches(Regex("^yandex\\.[a-z]{2,3}(\\.[a-z]{2})?$")) && path.startsWith("/maps"))
    }

    /** Extracts the first HTTP(S) or geo: URL from shared text. */
    fun extractUrl(text: String): String? {
        val geo = geoRegex.find(text)?.value
        if (geo != null) return geo
        return urlRegex.find(text)?.value
            ?.trimEnd('.', ',', ')', ']', '!', '?', ';')
            ?.let { if (it.startsWith("www.", true)) "https://$it" else it }
    }

    /** Parses shared text, a URL (and optional redirect-resolved URL), coordinates, or a place name. */
    fun parse(rawInput: String, resolvedUrl: String? = null): MapLocation? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        val sourceUrl = extractUrl(trimmed) ?: ""
        val targetUrl = resolvedUrl?.takeIf { it.isNotBlank() } ?: sourceUrl
        val textWithoutUrl = if (sourceUrl.isNotEmpty()) {
            trimmed.replace(sourceUrl, "").trim().trim('-', '·', '|', '\n', '\r')
        } else {
            ""
        }

        if (targetUrl.isNotEmpty()) {
            val fromUrl = parseUrl(targetUrl, sourceUrl, textWithoutUrl.ifBlank { null })
            if (fromUrl != null) return fromUrl
            // If resolvedUrl didn't yield anything, fall back to sourceUrl
            if (resolvedUrl != null && sourceUrl.isNotEmpty() && resolvedUrl != sourceUrl) {
                val fromSource = parseUrl(sourceUrl, sourceUrl, textWithoutUrl.ifBlank { null })
                if (fromSource != null) return fromSource
            }
        }

        rawCoordsRegex.matchEntire(trimmed)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lng = m.groupValues[2].toDoubleOrNull()
            if (validCoords(lat, lng)) {
                return MapLocation(lat = lat, lng = lng, sourceUrl = sourceUrl, resolvedUrl = targetUrl)
            }
        }

        embeddedCoordsRegex.find(trimmed)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lng = m.groupValues[2].toDoubleOrNull()
            if (validCoords(lat, lng)) {
                val label = trimmed.replace(m.value, "").trim().trim('(', ')', '-', ',', ' ')
                    .takeIf { it.isNotBlank() }
                return MapLocation(lat = lat, lng = lng, query = label, sourceUrl = sourceUrl, resolvedUrl = targetUrl)
            }
        }

        if (sourceUrl.isEmpty() && trimmed.isNotBlank()) {
            return MapLocation(query = trimmed, sourceUrl = "", resolvedUrl = "")
        }

        return null
    }

    private fun parseUrl(url: String, sourceUrl: String, fallbackLabel: String?): MapLocation? {
        if (url.startsWith("geo:", ignoreCase = true)) {
            return parseGeoUri(url, sourceUrl, fallbackLabel)
        }
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = (uri.host ?: "").lowercase(Locale.US).removePrefix("www.")
        val path = uri.rawPath ?: ""
        val queryParams = parseQueryParams(uri.rawQuery)
        val fragment = uri.rawFragment ?: ""

        var lat: Double? = null
        var lng: Double? = null
        var query: String? = null

        // 1. Exact pin coordinates (!3d<lat>!4d<lng>) in Google Maps URLs
        pin3d4dRegex.find(url)?.let { m ->
            val a = m.groupValues[1].toDoubleOrNull()
            val b = m.groupValues[2].toDoubleOrNull()
            if (validCoords(a, b)) { lat = a; lng = b }
        }

        // 2. Explicit coordinate query params (ll, sll, mlat/mlon, pin, pt, coordinate, center, to)
        if (lat == null || lng == null) {
            val mlat = queryParams["mlat"]?.toDoubleOrNull()
            val mlon = queryParams["mlon"]?.toDoubleOrNull()
            if (validCoords(mlat, mlon)) { lat = mlat; lng = mlon }
        }
        if (lat == null || lng == null) {
            val coordKeys = listOf("ll", "sll", "coordinate", "center", "pin", "destination", "daddr")
            for (k in coordKeys) {
                val v = queryParams[k] ?: continue
                parseCoordPair(v)?.let { (a, b) -> lat = a; lng = b }
                if (lat != null) break
            }
        }
        if (lat == null || lng == null) {
            queryParams["to"]?.removePrefix("ll.")?.let { v ->
                parseCoordPair(v)?.let { (a, b) -> lat = a; lng = b }
            }
        }
        // Yandex pt=lng,lat (note: longitude first!)
        if ((lat == null || lng == null) && host.startsWith("yandex.")) {
            queryParams["pt"]?.let { v ->
                parseCoordPair(v)?.let { (lon, la) ->
                    if (validCoords(la, lon)) { lat = la; lng = lon }
                }
            }
        }

        // 3. Path / fragment coordinates (HERE /l/lat,lng, OSM #map=z/lat/lng, Google /@lat,lng)
        if (lat == null || lng == null) {
            herePathRegex.find(path)?.let { m ->
                val a = m.groupValues[1].toDoubleOrNull()
                val b = m.groupValues[2].toDoubleOrNull()
                if (validCoords(a, b)) {
                    lat = a; lng = b
                    m.groupValues[3].takeIf { it.isNotBlank() }?.let { query = decode(it) }
                }
            }
        }
        if (lat == null || lng == null) {
            val fullHash = if (fragment.isNotBlank()) "#$fragment" else ""
            (osmHashRegex.find(fullHash) ?: osmandHashRegex.find(fullHash))?.let { m ->
                val a = m.groupValues[1].toDoubleOrNull()
                val b = m.groupValues[2].toDoubleOrNull()
                if (validCoords(a, b)) { lat = a; lng = b }
            }
        }
        if (lat == null || lng == null) {
            atCoordsRegex.find(url)?.let { m ->
                val a = m.groupValues[1].toDoubleOrNull()
                val b = m.groupValues[2].toDoubleOrNull()
                if (validCoords(a, b)) { lat = a; lng = b }
            }
        }

        // 4. Query text / place name
        val qParam = queryParams["q"]
            ?: queryParams["query"]
            ?: queryParams["text"]
            ?: queryParams["address"]
            ?: queryParams["name"]

        if (!qParam.isNullOrBlank()) {
            val coordFromQ = parseCoordPair(qParam)
            if (coordFromQ != null) {
                if (lat == null || lng == null) {
                    lat = coordFromQ.first
                    lng = coordFromQ.second
                }
            } else {
                query = cleanPlaceQuery(qParam)
            }
        }

        // 5. Google Maps /maps/place/<Name>/ or /maps/search/<Name>
        if (query.isNullOrBlank()) {
            (gmapsPlaceRegex.find(path) ?: gmapsSearchPathRegex.find(path))?.let { m ->
                val decoded = decode(m.groupValues[1]).replace('+', ' ').trim()
                val coordFromPath = parseCoordPair(decoded)
                if (coordFromPath != null) {
                    if (lat == null || lng == null) {
                        lat = coordFromPath.first
                        lng = coordFromPath.second
                    }
                } else if (decoded.isNotBlank()) {
                    query = decoded
                }
            }
        }

        if (query.isNullOrBlank() && !fallbackLabel.isNullOrBlank()) {
            query = fallbackLabel
        }

        val cid = (queryParams["ludocid"] ?: queryParams["cid"])
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        val countryHint = queryParams["gl"]
            ?.trim()
            ?.takeIf { it.length == 2 && it.all(Char::isLetter) }
            ?.lowercase(Locale.US)

        if (lat == null && query.isNullOrBlank() && cid == null) return null
        return MapLocation(
            lat = lat,
            lng = lng,
            query = query,
            sourceUrl = sourceUrl.ifBlank { url },
            resolvedUrl = url,
            cid = cid,
            countryHint = countryHint
        )
    }

    private fun parseGeoUri(geo: String, sourceUrl: String, fallbackLabel: String?): MapLocation? {
        val body = geo.substringAfter(':', "")
        val mainPart = body.substringBefore('?')
        val queryPart = body.substringAfter('?', "")
        val labelMatch = geoLabelRegex.find(mainPart)
        val coordPart = mainPart.substringBefore('(').substringBefore(';')

        var lat: Double? = null
        var lng: Double? = null
        parseCoordPair(coordPart)?.let { (a, b) ->
            if (!(a == 0.0 && b == 0.0)) {
                lat = a; lng = b
            }
        }

        var query = labelMatch?.groupValues?.get(1)?.let { decode(it) }?.takeIf { it.isNotBlank() }
        val params = parseQueryParams(queryPart)
        val qParam = params["q"]
        if (!qParam.isNullOrBlank()) {
            val qLabel = geoLabelRegex.find(qParam)?.groupValues?.get(1)?.let { decode(it) }
            val qCoords = parseCoordPair(qParam.substringBefore('('))
            if (qCoords != null && (lat == null || lng == null) && !(qCoords.first == 0.0 && qCoords.second == 0.0)) {
                lat = qCoords.first
                lng = qCoords.second
            }
            if (query.isNullOrBlank()) {
                query = qLabel ?: if (qCoords == null) cleanPlaceQuery(qParam) else null
            }
        }
        if (query.isNullOrBlank()) query = fallbackLabel
        if (lat == null && query.isNullOrBlank()) return null
        return MapLocation(lat = lat, lng = lng, query = query, sourceUrl = sourceUrl.ifBlank { geo }, resolvedUrl = geo)
    }

    /** Generates links for all supported map apps from a parsed location. */
    fun generateLinks(loc: MapLocation): List<MapLink> {
        val latStr = loc.lat?.let { formatCoord(it) }
        val lngStr = loc.lng?.let { formatCoord(it) }
        val coords = if (latStr != null && lngStr != null) "$latStr,$lngStr" else null
        val q = loc.query?.takeIf { it.isNotBlank() }
        val encQ = q?.let { encode(it) }

        val out = ArrayList<MapLink>()

        // Google Maps
        val gmapsUrl = when {
            coords != null -> "https://www.google.com/maps/search/?api=1&query=$coords"
            !loc.cid.isNullOrBlank() -> "https://maps.google.com/?cid=${loc.cid}"
            encQ != null -> "https://www.google.com/maps/search/?api=1&query=$encQ"
            else -> null
        }
        if (gmapsUrl != null) out.add(MapLink(MapApp.GOOGLE_MAPS, gmapsUrl))

        // Waze
        val wazeUrl = when {
            coords != null -> "https://waze.com/ul?ll=$coords&navigate=yes"
            encQ != null -> "https://waze.com/ul?q=$encQ&navigate=yes"
            else -> null
        }
        if (wazeUrl != null) out.add(MapLink(MapApp.WAZE, wazeUrl))

        // Organic Maps (uses geo: URI on Android, omaps.app/geo: for sharing)
        val organicGeo = when {
            coords != null && encQ != null -> "geo:$coords?q=$coords($encQ)"
            coords != null -> "geo:$coords?q=$coords"
            encQ != null -> "geo:0,0?q=$encQ"
            else -> null
        }
        if (organicGeo != null) out.add(MapLink(MapApp.ORGANIC_MAPS, organicGeo, organicGeo))

        // OsmAnd
        val osmandUrl = when {
            coords != null -> "https://osmand.net/map?pin=$coords#16/$latStr/$lngStr"
            encQ != null -> "geo:0,0?q=$encQ"
            else -> null
        }
        val osmandOpen = when {
            coords != null && encQ != null -> "geo:$coords?q=$coords($encQ)"
            coords != null -> "geo:$coords?q=$coords"
            encQ != null -> "geo:0,0?q=$encQ"
            else -> null
        }
        if (osmandUrl != null && osmandOpen != null) {
            out.add(MapLink(MapApp.OSMAND, osmandUrl, osmandOpen))
        }

        // Apple Maps
        val appleUrl = when {
            coords != null && encQ != null -> "https://maps.apple.com/?ll=$coords&q=$encQ"
            coords != null -> "https://maps.apple.com/?ll=$coords&q=$coords"
            encQ != null -> "https://maps.apple.com/?q=$encQ"
            else -> null
        }
        if (appleUrl != null) out.add(MapLink(MapApp.APPLE_MAPS, appleUrl))

        // OpenStreetMap
        val osmUrl = when {
            latStr != null && lngStr != null ->
                "https://www.openstreetmap.org/?mlat=$latStr&mlon=$lngStr#map=16/$latStr/$lngStr"
            encQ != null -> "https://www.openstreetmap.org/search?query=$encQ"
            else -> null
        }
        if (osmUrl != null) out.add(MapLink(MapApp.OPENSTREETMAP, osmUrl))

        // HERE WeGo
        val hereUrl = when {
            coords != null && encQ != null -> "https://share.here.com/l/$coords,$encQ"
            coords != null -> "https://share.here.com/l/$coords"
            encQ != null -> "https://wego.here.com/search/$encQ"
            else -> null
        }
        if (hereUrl != null) out.add(MapLink(MapApp.HERE_WEGO, hereUrl))

        // Yandex Maps
        val yandexUrl = when {
            latStr != null && lngStr != null -> "https://yandex.com/maps/?pt=$lngStr,$latStr&z=16&l=map"
            encQ != null -> "https://yandex.com/maps/?text=$encQ"
            else -> null
        }
        if (yandexUrl != null) out.add(MapLink(MapApp.YANDEX_MAPS, yandexUrl))

        // Universal Geo URI
        if (organicGeo != null) out.add(MapLink(MapApp.GEO_URI, organicGeo))

        return out
    }

    /** Formats a share-friendly block containing all generated map links. */
    fun formatShareAll(loc: MapLocation, links: List<MapLink>): String = buildString {
        append("📍 ").append(loc.displayLabel)
        if (loc.hasCoords && !loc.query.isNullOrBlank()) {
            append("\n").append(loc.coordsText)
        }
        for (link in links) {
            append("\n\n").append(link.app.displayName).append(":\n").append(link.url)
        }
    }

    /**
     * Returns a human-readable version of [url] for on-screen display by decoding
     * percent-encoded UTF-8 text (and `+` inside the query string), while leaving
     * malformed escape sequences untouched. Never use for intent/clipboard/network URLs.
     */
    fun formatDisplayUrl(url: String): String {
        val qIdx = url.indexOf('?')
        val hIdx = url.indexOf('#')
        val splitIdx = when {
            qIdx >= 0 && hIdx >= 0 -> minOf(qIdx, hIdx)
            qIdx >= 0 -> qIdx
            hIdx >= 0 -> hIdx
            else -> -1
        }
        return if (splitIdx < 0) {
            safeDecodePercent(url, plusAsSpace = false)
        } else {
            val base = safeDecodePercent(url.substring(0, splitIdx), plusAsSpace = false)
            val tail = safeDecodePercent(url.substring(splitIdx), plusAsSpace = true)
            base + tail
        }
    }

    private fun safeDecodePercent(s: String, plusAsSpace: Boolean): String {
        val sb = StringBuilder(s.length)
        var i = 0
        val bytes = ArrayList<Byte>()
        fun flushBytes() {
            if (bytes.isNotEmpty()) {
                sb.append(String(bytes.toByteArray(), StandardCharsets.UTF_8))
                bytes.clear()
            }
        }
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    bytes.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            flushBytes()
            sb.append(if (plusAsSpace && c == '+') ' ' else c)
            i++
        }
        flushBytes()
        return sb.toString()
    }

    private fun parseCoordPair(raw: String): Pair<Double, Double>? {
        val parts = raw.trim().split(',')
        if (parts.size < 2) return null
        val a = parts[0].trim().toDoubleOrNull() ?: return null
        val b = parts[1].trim().split(Regex("[\\s(;/]"))[0].toDoubleOrNull() ?: return null
        return if (validCoords(a, b)) a to b else null
    }

    private fun validCoords(lat: Double?, lng: Double?): Boolean =
        lat != null && lng != null && lat in -90.0..90.0 && lng in -180.0..180.0

    private fun formatCoord(v: Double): String =
        String.format(Locale.US, "%.6f", v).trimEnd('0').trimEnd('.')

    private fun cleanPlaceQuery(q: String): String =
        q.trim().replace(Regex("\\s+"), " ")

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = decode(pair.substring(0, eq))
            val v = decode(pair.substring(eq + 1))
            if (!map.containsKey(k)) map[k] = v
        }
        return map
    }

    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s, StandardCharsets.UTF_8.name()) }.getOrDefault(s)

    private fun encode(s: String): String =
        runCatching { URLEncoder.encode(s, StandardCharsets.UTF_8.name()) }.getOrDefault(s)
}
