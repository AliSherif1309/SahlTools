package com.sahl.tools

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Safely follows short map/search links (e.g. `share.google/...`, `maps.app.goo.gl/...`)
 * without cookies and with private/loopback IP protection, and provides location-biased
 * multi-source coordinate lookup (Android Geocoder, Photon, OpenStreetMap Nominatim)
 * when a link only carries a place name.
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

    data class GeocodedPlace(
        val lat: Double,
        val lng: Double,
        val displayName: String,
        val countryCode: String? = null
    )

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
     * Multi-source, location-biased coordinate lookup for a place name. Blocking.
     * Returns deduplicated candidates ranked by proximity to the device's cached location
     * and country hint (`gl=` param or cellular network country), so ambiguous names
     * prefer the user's region and still let the user pick another match if needed.
     */
    fun geocodePlaces(context: Context, query: String, countryHint: String? = null): List<GeocodedPlace> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()

        val biasLoc = getLastKnownLocation(context)
        val effectiveCountry = countryHint?.lowercase(Locale.US)?.takeIf { it.length == 2 }
            ?: detectNetworkCountry(context)

        val raw = ArrayList<GeocodedPlace>()

        // 1. Android Geocoder: try local bounding box first if cached location is available
        if (biasLoc != null) {
            raw.addAll(geocodeAndroidGeocoder(context, clean, biasLoc.latitude, biasLoc.longitude))
        }
        // 2. Android Geocoder: try country-scoped query when country is known and local box found nothing
        if (raw.isEmpty() && effectiveCountry != null) {
            val countryName = Locale("", effectiveCountry.uppercase(Locale.US)).getDisplayCountry(Locale.ENGLISH)
            if (countryName.isNotBlank() && !clean.contains(countryName, ignoreCase = true)) {
                raw.addAll(geocodeAndroidGeocoder(context, "$clean, $countryName", null, null))
            }
        }
        // 3. Android Geocoder global results (gives alternative cities/countries for the picker)
        raw.addAll(geocodeAndroidGeocoder(context, clean, null, null))

        // 4. Fallback to Photon & Nominatim if Android Geocoder returned nothing (e.g. non-GMS devices)
        if (raw.isEmpty()) {
            raw.addAll(geocodePhoton(clean, biasLoc?.latitude, biasLoc?.longitude))
        }
        if (raw.isEmpty()) {
            if (effectiveCountry != null) {
                raw.addAll(geocodeNominatim(clean, effectiveCountry))
            }
            raw.addAll(geocodeNominatim(clean, null))
        }

        return rankAndDeduplicate(
            candidates = raw,
            biasLat = biasLoc?.latitude,
            biasLng = biasLoc?.longitude,
            preferredCountry = effectiveCountry
        )
    }

    /** Ranks candidates by country hint & proximity to [biasLat]/[biasLng] and removes near-duplicates. */
    fun rankAndDeduplicate(
        candidates: List<GeocodedPlace>,
        biasLat: Double?,
        biasLng: Double?,
        preferredCountry: String?
    ): List<GeocodedPlace> {
        if (candidates.isEmpty()) return emptyList()
        val deduped = ArrayList<GeocodedPlace>()
        for (c in candidates) {
            val duplicate = deduped.any { existing ->
                abs(existing.lat - c.lat) < 0.005 && abs(existing.lng - c.lng) < 0.005
            }
            if (!duplicate) deduped.add(c)
        }
        val pref = preferredCountry?.lowercase(Locale.US)?.takeIf { it.length == 2 }
        return deduped.withIndex().sortedWith(
            compareBy<IndexedValue<GeocodedPlace>>(
                { item ->
                    if (pref != null && item.value.countryCode.equals(pref, ignoreCase = true)) 0 else 1
                },
                { item ->
                    if (biasLat != null && biasLng != null) {
                        approxDistanceKm(biasLat, biasLng, item.value.lat, item.value.lng)
                    } else {
                        0.0
                    }
                },
                { item -> item.index }
            )
        ).map { it.value }.take(5)
    }

    private fun approxDistanceKm(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = (lat2 - lat1) * 111.0
        val dLng = (lng2 - lng1) * 111.0 * cos(Math.toRadians((lat1 + lat2) / 2.0))
        return hypot(dLat, dLng)
    }

    @SuppressLint("MissingPermission")
    private fun getLastKnownLocation(context: Context): Location? {
        return try {
            val appCtx = context.applicationContext
            val hasFine = appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = appCtx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasFine && !hasCoarse) return null
            val lm = appCtx.getSystemService(LocationManager::class.java) ?: return null
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            providers.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                .maxByOrNull { it.time }
        } catch (_: Throwable) {
            null
        }
    }

    private fun detectNetworkCountry(context: Context): String? {
        return try {
            val tm = context.applicationContext.getSystemService(TelephonyManager::class.java) ?: return null
            val net = tm.networkCountryIso?.trim()?.lowercase(Locale.US)
            if (!net.isNullOrBlank() && net.length == 2) return net
            val sim = tm.simCountryIso?.trim()?.lowercase(Locale.US)
            if (!sim.isNullOrBlank() && sim.length == 2) return sim
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun geocodeAndroidGeocoder(
        context: Context,
        query: String,
        biasLat: Double?,
        biasLng: Double?
    ): List<GeocodedPlace> {
        return try {
            if (!Geocoder.isPresent()) return emptyList()
            val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
            val useBox = biasLat != null && biasLng != null
            val loLat = if (useBox) (biasLat!! - 1.5).coerceAtLeast(-90.0) else 0.0
            val loLng = if (useBox) (biasLng!! - 1.5).coerceAtLeast(-180.0) else 0.0
            val hiLat = if (useBox) (biasLat!! + 1.5).coerceAtMost(90.0) else 0.0
            val hiLng = if (useBox) (biasLng!! + 1.5).coerceAtMost(180.0) else 0.0

            val addresses: List<Address> = if (Build.VERSION.SDK_INT >= 33) {
                var result: List<Address> = emptyList()
                val latch = CountDownLatch(1)
                val listener = object : Geocoder.GeocodeListener {
                    override fun onGeocode(addrs: MutableList<Address>) {
                        result = addrs
                        latch.countDown()
                    }

                    override fun onError(errorMessage: String?) {
                        latch.countDown()
                    }
                }
                if (useBox) {
                    geocoder.getFromLocationName(query, 5, loLat, loLng, hiLat, hiLng, listener)
                } else {
                    geocoder.getFromLocationName(query, 5, listener)
                }
                latch.await(4, TimeUnit.SECONDS)
                result
            } else {
                @Suppress("DEPRECATION")
                if (useBox) {
                    geocoder.getFromLocationName(query, 5, loLat, loLng, hiLat, hiLng) ?: emptyList()
                } else {
                    geocoder.getFromLocationName(query, 5) ?: emptyList()
                }
            }
            addresses.filter { it.hasLatitude() && it.hasLongitude() }.map { addr ->
                val label = addr.getAddressLine(0)?.takeIf { it.isNotBlank() }
                    ?: listOfNotNull(addr.featureName, addr.locality, addr.countryName)
                        .distinct()
                        .joinToString(", ")
                        .ifBlank { query }
                GeocodedPlace(
                    lat = addr.latitude,
                    lng = addr.longitude,
                    displayName = label,
                    countryCode = addr.countryCode?.lowercase(Locale.US)
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Fuzzy OSM-based geocoder via Komoot Photon. Blocking. */
    fun geocodePhoton(query: String, biasLat: Double? = null, biasLng: Double? = null): List<GeocodedPlace> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val biasParams = if (biasLat != null && biasLng != null) "&lat=$biasLat&lon=$biasLng" else ""
            val url = "https://photon.komoot.io/api/?limit=5&q=$encoded$biasParams"
            val con = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "SahlTools/${BuildConfig.VERSION_NAME} (Android)")
                setRequestProperty("Accept", "application/json")
            }
            if (con.responseCode != 200) {
                con.disconnect()
                return emptyList()
            }
            val body = con.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            con.disconnect()
            val features = JSONObject(body).optJSONArray("features") ?: return emptyList()
            val out = ArrayList<GeocodedPlace>()
            for (i in 0 until features.length()) {
                val item = features.getJSONObject(i)
                val coords = item.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                if (coords.length() < 2) continue
                val lon = coords.getDouble(0)
                val lat = coords.getDouble(1)
                val props = item.optJSONObject("properties")
                val name = listOfNotNull(
                    props?.optString("name")?.takeIf { it.isNotBlank() },
                    props?.optString("city")?.takeIf { it.isNotBlank() },
                    props?.optString("country")?.takeIf { it.isNotBlank() }
                ).distinct().joinToString(", ").ifBlank { query }
                val cc = props?.optString("countrycode")?.takeIf { it.length == 2 }?.lowercase(Locale.US)
                out.add(GeocodedPlace(lat, lon, name, cc))
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Optional coordinate lookup via OpenStreetMap Nominatim. Blocking. */
    fun geocodeNominatim(query: String, countryCode: String? = null): List<GeocodedPlace> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val ccParam = countryCode?.takeIf { it.length == 2 }?.let { "&countrycodes=$it" } ?: ""
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&addressdetails=1&limit=5&q=$encoded$ccParam"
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
                return emptyList()
            }
            val body = con.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            con.disconnect()
            val arr = JSONArray(body)
            val out = ArrayList<GeocodedPlace>()
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val lat = item.getString("lat").toDoubleOrNull() ?: continue
                val lon = item.getString("lon").toDoubleOrNull() ?: continue
                val name = item.optString("display_name", query)
                val cc = item.optJSONObject("address")?.optString("country_code")?.takeIf { it.length == 2 }?.lowercase(Locale.US)
                out.add(GeocodedPlace(lat, lon, name, cc))
            }
            out
        } catch (_: Throwable) {
            emptyList()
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
