package com.sahl.tools

import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Safely follows short map/search links (e.g. `share.google/...`, `maps.app.goo.gl/...`)
 * without cookies and with private/loopback IP protection, and provides multi-source
 * coordinate lookup (Android Geocoder, Photon, OpenStreetMap Nominatim) when a link
 * only carries a place name.
 */
object MapLinkResolver {
    private const val MAX_HOPS = 6
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val metaRefreshRegex = Regex(
        """<meta[^>]+http-equiv=["']?refresh["']?[^>]+content=["'][^"']*url=([^"'>\s]+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val canonicalRegex = Regex(
        """<link[^>]+rel=["']canonical["'][^>]+href=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val embeddedGoogleUrlRegex = Regex(
        """https://(?:www\.)?google\.[a-z.]+/(?:maps|search)\?[^"'\s<>\\]+""",
        RegexOption.IGNORE_CASE
    )
    private val relaxPrefixRegex = Regex(
        """^(?:(?:فندق|مطعم|مقهى|كافيه|كوفي|كافتيريا|منتجع|شاليه|مول|سوق|حديقة|مسجد|جامع|مستشفى|عيادة|مركز|شركة|مكتب|معرض|محل|متجر|hotel|resort|restaurant|cafe|coffee\s+shop|mall|park|mosque|hospital|clinic|center|centre)\s+(?:و\s*|and\s+|&\s+)?)+""",
        RegexOption.IGNORE_CASE
    )

    data class GeocodedPlace(val lat: Double, val lng: Double, val displayName: String)

    /** Follows redirects up to [MAX_HOPS] times and returns the hop chain (starting with [startUrl]). */
    fun resolveRedirects(startUrl: String): List<String> {
        val hops = ArrayList<String>()
        var current = startUrl
        hops.add(current)

        for (i in 0 until MAX_HOPS) {
            val uri = runCatching { Uri.parse(current) }.getOrNull() ?: break
            val scheme = uri.scheme?.lowercase(Locale.US) ?: break
            if (scheme != "http" && scheme != "https") break
            val host = uri.host ?: break
            if (isPrivateOrLoopback(host)) break

            val next = fetchNextHop(current) ?: break
            val resolvedNext = runCatching { URL(URL(current), next).toString() }.getOrNull() ?: break
            val nextScheme = Uri.parse(resolvedNext).scheme?.lowercase(Locale.US) ?: ""
            if (resolvedNext in hops) break
            hops.add(resolvedNext)
            if (nextScheme != "http" && nextScheme != "https") break
            current = resolvedNext
        }
        return hops
    }

    private fun fetchNextHop(url: String): String? {
        // share.google often requires GET rather than HEAD to return 302 Location or HTML redirect
        val useGetFirst = isShareShortener(url)
        if (!useGetFirst) {
            fetchHeaderRedirect(url, "HEAD")?.let { return it }
        }
        return fetchGetRedirectOrMeta(url)
    }

    private fun isShareShortener(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase(Locale.US)?.removePrefix("www.") ?: return false
        return host == "share.google" || host == "maps.app.goo.gl" || host == "goo.gl"
    }

    private fun fetchHeaderRedirect(url: String, method: String): String? = try {
        val con = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            connectTimeout = 5000
            readTimeout = 5000
            setRequestProperty("User-Agent", MOBILE_UA)
        }
        val code = con.responseCode
        val loc = if (code in 300..399) con.getHeaderField("Location") else null
        con.disconnect()
        loc?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
        null
    }

    private fun fetchGetRedirectOrMeta(url: String): String? {
        return try {
            val con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", MOBILE_UA)
            }
            val code = con.responseCode
            val loc = if (code in 300..399) con.getHeaderField("Location") else null
            if (!loc.isNullOrBlank()) {
                con.disconnect()
                return loc
            }
            var htmlNext: String? = null
            if (code in 200..299 && isShareShortener(url)) {
                val bytes = con.inputStream.use { input ->
                    val buf = ByteArray(32768)
                    var total = 0
                    while (total < buf.size) {
                        val r = input.read(buf, total, buf.size - total)
                        if (r <= 0) break
                        total += r
                    }
                    String(buf, 0, total, Charsets.UTF_8)
                }
                htmlNext = metaRefreshRegex.find(bytes)?.groupValues?.get(1)
                    ?: canonicalRegex.find(bytes)?.groupValues?.get(1)
                    ?: embeddedGoogleUrlRegex.find(bytes)?.value
            }
            con.disconnect()
            htmlNext?.replace("&amp;", "&")?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Multi-source coordinate lookup for a place name. Blocking.
     * Tries: Android [Geocoder] -> Komoot Photon -> OpenStreetMap Nominatim -> relaxed-query retry.
     */
    fun geocodePlace(context: Context, query: String): GeocodedPlace? {
        val clean = query.trim()
        if (clean.isEmpty()) return null

        geocodeAndroidGeocoder(context, clean)?.let { return it }
        geocodePhoton(clean)?.let { return it }
        geocodeNominatim(clean)?.let { return it }

        val relaxed = relaxPlaceQuery(clean) ?: return null
        geocodeAndroidGeocoder(context, relaxed)?.let { return it }
        geocodePhoton(relaxed)?.let { return it }
        return geocodeNominatim(relaxed)
    }

    /** Strips generic leading venue-type prefixes (Arabic/English) to improve fuzzy geocoding fallback. */
    fun relaxPlaceQuery(query: String): String? {
        val trimmed = query.trim()
        val stripped = relaxPrefixRegex.replace(trimmed, "")
            .trim()
            .trim('-', '·', '|', ',')
            .trim()
        if (stripped.length < 4 || stripped.equals(trimmed, ignoreCase = true)) return null
        return stripped
    }

    private fun geocodeAndroidGeocoder(context: Context, query: String): GeocodedPlace? {
        return try {
            if (!Geocoder.isPresent()) return null
            val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
            val addresses: List<Address> = if (Build.VERSION.SDK_INT >= 33) {
                var result: List<Address> = emptyList()
                val latch = CountDownLatch(1)
                geocoder.getFromLocationName(query, 3, object : Geocoder.GeocodeListener {
                    override fun onGeocode(addrs: MutableList<Address>) {
                        result = addrs
                        latch.countDown()
                    }

                    override fun onError(errorMessage: String?) {
                        latch.countDown()
                    }
                })
                latch.await(4, TimeUnit.SECONDS)
                result
            } else {
                @Suppress("DEPRECATION")
                geocoder.getFromLocationName(query, 3) ?: emptyList()
            }
            val first = addresses.firstOrNull { it.hasLatitude() && it.hasLongitude() } ?: return null
            val label = first.getAddressLine(0)?.takeIf { it.isNotBlank() }
                ?: listOfNotNull(first.featureName, first.locality, first.countryName)
                    .distinct()
                    .joinToString(", ")
                    .ifBlank { query }
            GeocodedPlace(first.latitude, first.longitude, label)
        } catch (_: Throwable) {
            null
        }
    }

    /** Fuzzy OSM-based geocoder via Komoot Photon. Blocking. */
    fun geocodePhoton(query: String): GeocodedPlace? {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://photon.komoot.io/api/?limit=1&q=$encoded"
            val con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "SahlTools/${BuildConfig.VERSION_NAME} (Android)")
                setRequestProperty("Accept", "application/json")
            }
            if (con.responseCode != 200) {
                con.disconnect()
                return null
            }
            val body = con.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            con.disconnect()
            val features = JSONObject(body).optJSONArray("features") ?: return null
            if (features.length() == 0) return null
            val first = features.getJSONObject(0)
            val coords = first.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return null
            if (coords.length() < 2) return null
            val lon = coords.getDouble(0)
            val lat = coords.getDouble(1)
            val props = first.optJSONObject("properties")
            val name = listOfNotNull(
                props?.optString("name")?.takeIf { it.isNotBlank() },
                props?.optString("city")?.takeIf { it.isNotBlank() },
                props?.optString("country")?.takeIf { it.isNotBlank() }
            ).distinct().joinToString(", ").ifBlank { query }
            GeocodedPlace(lat, lon, name)
        } catch (_: Throwable) {
            null
        }
    }

    /** Optional coordinate lookup via OpenStreetMap Nominatim. Blocking. */
    fun geocodeNominatim(query: String): GeocodedPlace? {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&q=$encoded"
            val con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "SahlTools/${BuildConfig.VERSION_NAME} (Android)")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Language", "ar,en")
            }
            if (con.responseCode != 200) {
                con.disconnect()
                return null
            }
            val body = con.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            con.disconnect()
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            val first = arr.getJSONObject(0)
            val lat = first.getString("lat").toDoubleOrNull() ?: return null
            val lon = first.getString("lon").toDoubleOrNull() ?: return null
            val name = first.optString("display_name", query)
            GeocodedPlace(lat, lon, name)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isPrivateOrLoopback(host: String): Boolean {
        val h = host.lowercase(Locale.US)
        if (h == "localhost" || h == "::1" || h == "[::1]") return true
        return try {
            val addr = InetAddress.getByName(h)
            addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress
        } catch (_: Throwable) {
            false
        }
    }
}
