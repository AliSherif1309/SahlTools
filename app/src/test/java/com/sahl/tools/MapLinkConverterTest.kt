package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapLinkConverterTest {

    @Test
    fun detectsMapUrls() {
        assertTrue(MapLinkConverter.isMapUrl("https://share.google/Abipit6WrlwozRQMt"))
        assertTrue(MapLinkConverter.isMapUrl("https://maps.app.goo.gl/AbCdEf123"))
        assertTrue(MapLinkConverter.isMapUrl("https://www.google.com/maps/place/Souq+Waqif/@25.2877,51.5333,17z"))
        assertTrue(MapLinkConverter.isMapUrl("https://waze.com/ul?ll=25.2877,51.5333&navigate=yes"))
        assertTrue(MapLinkConverter.isMapUrl("https://maps.apple.com/?ll=25.2877,51.5333"))
        assertTrue(MapLinkConverter.isMapUrl("https://www.openstreetmap.org/?mlat=25.2877&mlon=51.5333#map=16/25.2877/51.5333"))
        assertTrue(MapLinkConverter.isMapUrl("geo:25.2877,51.5333?q=Souq+Waqif"))

        assertFalse(MapLinkConverter.isMapUrl("https://example.com/article"))
        assertFalse(MapLinkConverter.isMapUrl("https://www.google.com/search?q=weather"))
    }

    @Test
    fun parsesShareGoogleRedirectToGoogleSearch() {
        val raw = "https://share.google/Abipit6WrlwozRQMt"
        val resolved = "https://www.google.com/search?q=Souq+Waqif+Doha&kgmid=%2Fm%2F0c02b9&hl=en"
        val loc = MapLinkConverter.parse(raw, resolved)
        assertNotNull(loc)
        assertFalse(loc!!.hasCoords)
        assertEquals("Souq Waqif Doha", loc.query)

        val links = MapLinkConverter.generateLinks(loc)
        val gmaps = links.first { it.app == MapLinkConverter.MapApp.GOOGLE_MAPS }
        val waze = links.first { it.app == MapLinkConverter.MapApp.WAZE }
        val organic = links.first { it.app == MapLinkConverter.MapApp.ORGANIC_MAPS }
        val apple = links.first { it.app == MapLinkConverter.MapApp.APPLE_MAPS }

        assertEquals("https://www.google.com/maps/search/?api=1&query=Souq+Waqif+Doha", gmaps.url)
        assertEquals("https://waze.com/ul?q=Souq+Waqif+Doha&navigate=yes", waze.url)
        assertEquals("geo:0,0?q=Souq+Waqif+Doha", organic.url)
        assertEquals("https://maps.apple.com/?q=Souq+Waqif+Doha", apple.url)
    }

    @Test
    fun parsesArabicShareGoogleSearchRedirect() {
        val raw = "سوق واقف\nhttps://share.google/Abipit6WrlwozRQMt"
        val resolved = "https://www.google.com/search?q=%D8%B3%D9%88%D9%82+%D9%88%D8%A7%D9%82%D9%81&kgmid=%2Fm%2F01"
        val loc = MapLinkConverter.parse(raw, resolved)
        assertNotNull(loc)
        assertEquals("سوق واقف", loc!!.query)
    }

    @Test
    fun prioritizesExactPin3d4dOverViewportAtCoordsInGoogleMaps() {
        val url = "https://www.google.com/maps/place/Museum+of+Islamic+Art/@25.295000,51.540000,15z/data=!3m1!4b1!4m6!3m5!1s0x0:0x0!8m2!3d25.295284!4d51.539154!16s"
        val loc = MapLinkConverter.parse(url)
        assertNotNull(loc)
        assertTrue(loc!!.hasCoords)
        assertEquals(25.295284, loc.lat!!, 0.000001)
        assertEquals(51.539154, loc.lng!!, 0.000001)
        assertEquals("Museum of Islamic Art", loc.query)

        val links = MapLinkConverter.generateLinks(loc)
        assertEquals(
            "https://www.google.com/maps/search/?api=1&query=25.295284,51.539154",
            links.first { it.app == MapLinkConverter.MapApp.GOOGLE_MAPS }.url
        )
        assertEquals(
            "https://waze.com/ul?ll=25.295284,51.539154&navigate=yes",
            links.first { it.app == MapLinkConverter.MapApp.WAZE }.url
        )
        assertEquals(
            "geo:25.295284,51.539154?q=25.295284,51.539154(Museum+of+Islamic+Art)",
            links.first { it.app == MapLinkConverter.MapApp.ORGANIC_MAPS }.url
        )
        assertEquals(
            "https://osmand.net/map?pin=25.295284,51.539154#16/25.295284/51.539154",
            links.first { it.app == MapLinkConverter.MapApp.OSMAND }.url
        )
        assertEquals(
            "https://www.openstreetmap.org/?mlat=25.295284&mlon=51.539154#map=16/25.295284/51.539154",
            links.first { it.app == MapLinkConverter.MapApp.OPENSTREETMAP }.url
        )
        assertEquals(
            "https://yandex.com/maps/?pt=51.539154,25.295284&z=16&l=map",
            links.first { it.app == MapLinkConverter.MapApp.YANDEX_MAPS }.url
        )
    }

    @Test
    fun parsesWazeAppleOsmHereAndGeoLinks() {
        val waze = MapLinkConverter.parse("https://waze.com/ul?ll=25.2854,51.5310&navigate=yes")!!
        assertEquals(25.2854, waze.lat!!, 0.0001)
        assertEquals(51.5310, waze.lng!!, 0.0001)

        val apple = MapLinkConverter.parse("https://maps.apple.com/?ll=25.2854,51.5310&q=Doha+Corniche")!!
        assertEquals(25.2854, apple.lat!!, 0.0001)
        assertEquals(51.5310, apple.lng!!, 0.0001)
        assertEquals("Doha Corniche", apple.query)

        val osm = MapLinkConverter.parse("https://www.openstreetmap.org/?mlat=25.2854&mlon=51.5310#map=16/25.2854/51.5310")!!
        assertEquals(25.2854, osm.lat!!, 0.0001)
        assertEquals(51.5310, osm.lng!!, 0.0001)

        val here = MapLinkConverter.parse("https://share.here.com/l/25.2854,51.5310,Corniche")!!
        assertEquals(25.2854, here.lat!!, 0.0001)
        assertEquals(51.5310, here.lng!!, 0.0001)
        assertEquals("Corniche", here.query)

        val geo = MapLinkConverter.parse("geo:25.2854,51.5310?q=25.2854,51.5310(My+Pin)")!!
        assertEquals(25.2854, geo.lat!!, 0.0001)
        assertEquals(51.5310, geo.lng!!, 0.0001)
        assertEquals("My Pin", geo.query)
    }

    @Test
    fun parsesRawCoordinatesAndShareAllFormatting() {
        val loc = MapLinkConverter.parse("25.2854, 51.5310")
        assertNotNull(loc)
        assertEquals("25.2854, 51.531", loc!!.coordsText)
        val links = MapLinkConverter.generateLinks(loc)
        val all = MapLinkConverter.formatShareAll(loc, links)
        assertTrue(all.contains("Google Maps:"))
        assertTrue(all.contains("Waze:"))
        assertTrue(all.contains("Organic Maps:"))
        assertTrue(all.contains("OpenStreetMap:"))

        assertNull(MapLinkConverter.parse("   "))
    }

    @Test
    fun formatsDisplayUrlWithReadableArabicAndHandlesMalformedPercent() {
        val encoded = "https://www.google.com/maps/search/?api=1&query=%D9%81%D9%86%D8%AF%D9%82+%D9%88%D9%85%D8%B7%D8%B9%D9%85+%D9%82%D8%B5%D8%B1+%D8%A7%D9%84%D8%AC%D8%A7%D8%AF%D8%B1%D9%8A%D8%A9"
        assertEquals(
            "https://www.google.com/maps/search/?api=1&query=فندق ومطعم قصر الجادرية",
            MapLinkConverter.formatDisplayUrl(encoded)
        )
        assertEquals(
            "https://example.com/100%done?q=a b",
            MapLinkConverter.formatDisplayUrl("https://example.com/100%done?q=a+b")
        )
    }

    @Test
    fun extractsLudocidForGoogleMapsWhenNoCoords() {
        val raw = "https://share.google/SMTIqwRDYHoCZAqck"
        val resolved = "https://www.google.com/search?q=%D9%81%D9%86%D8%AF%D9%82+%D9%82%D8%B5%D8%B1&ludocid=123456789012345"
        val loc = MapLinkConverter.parse(raw, resolved)
        assertNotNull(loc)
        assertEquals("123456789012345", loc!!.cid)

        val links = MapLinkConverter.generateLinks(loc)
        val gmaps = links.first { it.app == MapLinkConverter.MapApp.GOOGLE_MAPS }
        assertEquals("https://maps.google.com/?cid=123456789012345", gmaps.url)
    }

    @Test
    fun extractsCountryHintAndRanksNearbyCountryMatchesFirst() {
        val raw = "https://share.google/SMTIqwRDYHoCZAqck"
        val resolved = "https://www.google.com/search?q=%D9%81%D9%86%D8%AF%D9%82+%D9%88%D9%85%D8%B7%D8%B9%D9%85+%D9%82%D8%B5%D8%B1+%D8%A7%D9%84%D8%AC%D8%A7%D8%AF%D8%B1%D9%8A%D8%A9&gl=SA"
        val loc = MapLinkConverter.parse(raw, resolved)
        assertNotNull(loc)
        assertEquals("sa", loc!!.countryHint)

        val baghdad = MapLinkResolver.GeocodedPlace(33.286351, 44.398809, "Baghdad, Iraq", "iq")
        val mecca = MapLinkResolver.GeocodedPlace(21.4225, 39.8262, "Makkah, Saudi Arabia", "sa")
        val meccaDup = MapLinkResolver.GeocodedPlace(21.4229, 39.8265, "Makkah Duplicate", "sa")

        val ranked = MapLinkResolver.rankAndDeduplicate(
            candidates = listOf(baghdad, mecca, meccaDup),
            biasLat = 21.42,
            biasLng = 39.82,
            preferredCountry = "sa"
        )
        assertEquals(2, ranked.size)
        assertEquals("Makkah, Saudi Arabia", ranked[0].displayName)
        assertEquals("Baghdad, Iraq", ranked[1].displayName)
    }
}
