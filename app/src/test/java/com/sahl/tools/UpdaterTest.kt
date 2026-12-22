package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class UpdaterTest {

    @Test
    fun parseVersionSegmentsHandlesPrefixAndSuffix() {
        assertEquals(listOf(1, 81), Updater.parseVersionSegments("v1.81"))
        assertEquals(listOf(1, 81), Updater.parseVersionSegments("V1.81"))
        assertEquals(listOf(1, 80), Updater.parseVersionSegments(" 1.80 "))
        assertEquals(listOf(2, 3, 1), Updater.parseVersionSegments("v2.03.1-beta1"))
        assertEquals(listOf(10, 0), Updater.parseVersionSegments("v10.0+build42"))
        assertNull(Updater.parseVersionSegments("latest"))
        assertNull(Updater.parseVersionSegments("v1..81"))
        assertNull(Updater.parseVersionSegments(""))
    }

    @Test
    fun isNewerVersionComparesNumerically() {
        assertTrue(Updater.isNewerVersion("v1.81", "1.80"))
        assertTrue(Updater.isNewerVersion("1.81", "1.80"))
        assertTrue(Updater.isNewerVersion("v1.100", "1.99"))
        assertTrue(Updater.isNewerVersion("v2.0", "1.99"))
        assertTrue(Updater.isNewerVersion("v1.81.1", "1.81"))
        assertTrue(Updater.isNewerVersion("v1.10", "1.9"))

        assertFalse(Updater.isNewerVersion("v1.81", "1.81"))
        assertFalse(Updater.isNewerVersion("v1.08", "1.8"))
        assertFalse(Updater.isNewerVersion("v1.80", "1.81"))
        assertFalse(Updater.isNewerVersion("v1.81.0", "1.81"))
        assertFalse(Updater.isNewerVersion("not-a-version", "1.81"))
    }

    @Test
    fun parseTagFromReleaseUrlHandlesAbsoluteRelativeAndQuery() {
        assertEquals(
            "v1.81",
            Updater.parseTagFromReleaseUrl("https://github.com/AliSherif1309/SahlTools/releases/tag/v1.81")
        )
        assertEquals(
            "v1.82",
            Updater.parseTagFromReleaseUrl("/AliSherif1309/SahlTools/releases/tag/v1.82?utm=app#top")
        )
        assertEquals(
            "v1.83",
            Updater.parseTagFromReleaseUrl("https://github.com/AliSherif1309/SahlTools/releases/tag/v1.83/")
        )
        assertNull(Updater.parseTagFromReleaseUrl("https://github.com/AliSherif1309/SahlTools/releases"))
        assertNull(Updater.parseTagFromReleaseUrl("https://github.com/AliSherif1309/SahlTools/releases/tag/"))
    }

    @Test
    fun buildDirectApkUrlMatchesReleaseConvention() {
        assertEquals(
            "https://github.com/AliSherif1309/SahlTools/releases/download/v1.81/SahlTools-v1.81.apk",
            Updater.buildDirectApkUrl("v1.81")
        )
    }

    @Test
    fun checkForUpdateParsesApiReleaseAndPrefersNonDebugApk() {
        val json = """
            {
              "tag_name": "v1.82",
              "body": "Upgrade silenced call card\nMore details",
              "assets": [
                {"name": "SahlTools-v1.82-debug.apk", "browser_download_url": "https://example.com/debug.apk"},
                {"name": "SahlTools-v1.82.apk", "browser_download_url": "https://example.com/SahlTools-v1.82.apk"}
              ]
            }
        """.trimIndent()

        var webCalled = false
        val result = Updater.checkForUpdate(
            currentVersion = "1.81",
            apiRequest = { Updater.HttpResponse(code = 200, body = json) },
            webLatestRequest = {
                webCalled = true
                Updater.HttpResponse(code = 500)
            }
        )

        assertFalse(webCalled)
        assertTrue(result is Updater.CheckResult.UpdateAvailable)
        val release = (result as Updater.CheckResult.UpdateAvailable).release
        assertEquals("v1.82", release.name)
        assertEquals("https://example.com/SahlTools-v1.82.apk", release.apkUrl)
        assertEquals("Upgrade silenced call card", release.notes)
    }

    @Test
    fun checkForUpdateReturnsUpToDateWhenApiMatchesOrIsOlder() {
        val json = """{"tag_name": "v1.81", "assets": []}"""
        val result = Updater.checkForUpdate(
            currentVersion = "1.81",
            apiRequest = { Updater.HttpResponse(code = 200, body = json) },
            webLatestRequest = { Updater.HttpResponse(code = 500) }
        )
        assertEquals(Updater.CheckResult.UpToDate("1.81"), result)
    }

    @Test
    fun checkForUpdateFallsBackToRedirectOnHttp403() {
        val result = Updater.checkForUpdate(
            currentVersion = "1.80",
            apiRequest = { Updater.HttpResponse(code = 403, body = """{"message":"API rate limit exceeded"}""") },
            webLatestRequest = {
                Updater.HttpResponse(
                    code = 302,
                    location = "https://github.com/AliSherif1309/SahlTools/releases/tag/v1.81"
                )
            }
        )

        assertTrue(result is Updater.CheckResult.UpdateAvailable)
        val release = (result as Updater.CheckResult.UpdateAvailable).release
        assertEquals("v1.81", release.name)
        assertEquals(
            "https://github.com/AliSherif1309/SahlTools/releases/download/v1.81/SahlTools-v1.81.apk",
            release.apkUrl
        )
        assertEquals(Updater.versionToCode("v1.81"), release.code)
    }

    @Test
    fun checkForUpdateFallsBackToRedirectOnHttp429AndReportsUpToDate() {
        val result = Updater.checkForUpdate(
            currentVersion = "1.81",
            apiRequest = { Updater.HttpResponse(code = 429) },
            webLatestRequest = {
                Updater.HttpResponse(
                    code = 302,
                    location = "https://github.com/AliSherif1309/SahlTools/releases/tag/v1.81"
                )
            }
        )
        assertEquals(Updater.CheckResult.UpToDate("1.81"), result)
    }

    @Test
    fun checkForUpdateFallsBackToFinalUrlWhenRedirectsFollowed() {
        val result = Updater.checkForUpdate(
            currentVersion = "1.80",
            apiRequest = { throw SocketTimeoutException("Read timed out") },
            webLatestRequest = {
                Updater.HttpResponse(
                    code = 200,
                    finalUrl = "https://github.com/AliSherif1309/SahlTools/releases/tag/v1.81"
                )
            }
        )
        assertTrue(result is Updater.CheckResult.UpdateAvailable)
        assertEquals("v1.81", (result as Updater.CheckResult.UpdateAvailable).release.name)
    }

    @Test
    fun checkForUpdateNeverReturnsUpToDateWhenBothApiAndFallbackFail() {
        val rateLimitFailure = Updater.checkForUpdate(
            currentVersion = "1.80",
            apiRequest = { Updater.HttpResponse(code = 403) },
            webLatestRequest = { Updater.HttpResponse(code = 503) }
        )
        assertTrue(rateLimitFailure is Updater.CheckResult.Failed)
        rateLimitFailure as Updater.CheckResult.Failed
        assertEquals("HTTP 403", rateLimitFailure.reason)
        assertEquals(403, rateLimitFailure.statusCode)

        val dnsFailure = Updater.checkForUpdate(
            currentVersion = "1.80",
            apiRequest = { throw UnknownHostException("api.github.com") },
            webLatestRequest = { throw UnknownHostException("github.com") }
        )
        assertTrue(dnsFailure is Updater.CheckResult.Failed)
        assertEquals("No connection", (dnsFailure as Updater.CheckResult.Failed).reason)

        val parseFailure = Updater.checkForUpdate(
            currentVersion = "1.80",
            apiRequest = { Updater.HttpResponse(code = 200, body = "{not-json") },
            webLatestRequest = { Updater.HttpResponse(code = 500) }
        )
        assertTrue(parseFailure is Updater.CheckResult.Failed)
    }
}
