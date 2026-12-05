package com.sahl.tools

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SettingsBackupTest {

    /** Minimal in-memory SharedPreferences fake for pure JVM unit tests. */
    private class InMemoryPrefs(initial: Map<String, Any> = emptyMap()) : SharedPreferences {
        private val store = LinkedHashMap<String, Any>(initial)

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(store)
        override fun getString(key: String, defValue: String?): String? = store[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (store[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = store[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = store[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = store[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = store[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = store.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private var clearFlag = false
            private val updates = LinkedHashMap<String, Any?>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { updates[key] = values?.let { LinkedHashSet(it) } }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { updates[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { updates[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearFlag = true }

            override fun commit(): Boolean {
                if (clearFlag) store.clear()
                for ((k, v) in updates) {
                    if (v == null) store.remove(k) else store[k] = v
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    @Test
    fun roundTripPreservesAllPreferenceTypesAndExactValues() {
        val original = linkedMapOf<String, Any>(
            "flag_true" to true,
            "flag_false" to false,
            "dimLevel" to 42,
            "negInt" to -7,
            "timestampLong" to 1733412000123L,
            "smallLong" to 5L,
            "ratioFloat" to 3.25f,
            "wholeFloat" to 2.0f,
            "plainString" to "hello \"sahl\"\nأدوات سهل\t\\path",
            "emptyString" to "",
            "pinned_tools" to setOf("quick_dim", "util_fr_t", "util_net_diag_t"),
            "emptySet" to emptySet<String>(),
        )

        val json = SettingsBackup.serialize(original, exportedAtMs = 1700000000000L)
        assertTrue(json.contains("\"schemaVersion\": 1"))
        assertTrue(json.contains("\"app\": \"Sahl Tools\""))

        val restored = SettingsBackup.deserialize(json)
        assertEquals(original.size, restored.size)

        assertTrue(restored["flag_true"] is Boolean)
        assertEquals(true, restored["flag_true"])
        assertEquals(false, restored["flag_false"])

        assertTrue(restored["dimLevel"] is Int)
        assertEquals(42, restored["dimLevel"])
        assertEquals(-7, restored["negInt"])

        assertTrue(restored["timestampLong"] is Long)
        assertEquals(1733412000123L, restored["timestampLong"])
        assertTrue(restored["smallLong"] is Long)
        assertEquals(5L, restored["smallLong"])

        assertTrue(restored["ratioFloat"] is Float)
        assertEquals(3.25f, restored["ratioFloat"] as Float, 0.0001f)
        assertTrue(restored["wholeFloat"] is Float)
        assertEquals(2.0f, restored["wholeFloat"] as Float, 0.0001f)

        assertTrue(restored["plainString"] is String)
        assertEquals("hello \"sahl\"\nأدوات سهل\t\\path", restored["plainString"])
        assertEquals("", restored["emptyString"])

        assertTrue(restored["pinned_tools"] is Set<*>)
        assertEquals(setOf("quick_dim", "util_fr_t", "util_net_diag_t"), restored["pinned_tools"])
        assertEquals(emptySet<String>(), restored["emptySet"])
    }

    @Test
    fun exportAndImportIntoSharedPreferencesReplacesWithExactTypes() {
        val source = InMemoryPrefs(
            mapOf(
                "wantLinks" to true,
                "freezeDelay" to 15,
                "wf_auto_dns_at" to 987654321098L,
                "scale" to 1.5f,
                "freezeMode" to "suspend",
                "freezeList" to setOf("com.example.a", "com.example.b"),
            )
        )
        val json = SettingsBackup.exportFromPrefs(source, exportedAtMs = 123456L)

        val target = InMemoryPrefs(mapOf("stale_key" to "old_value"))
        val count = SettingsBackup.importIntoPrefs(target, json)

        assertEquals(6, count)
        assertFalse(target.contains("stale_key"))
        assertEquals(true, target.getBoolean("wantLinks", false))
        assertEquals(15, target.getInt("freezeDelay", 0))
        assertEquals(987654321098L, target.getLong("wf_auto_dns_at", 0L))
        assertEquals(1.5f, target.getFloat("scale", 0f), 0.0001f)
        assertEquals("suspend", target.getString("freezeMode", null))
        assertEquals(setOf("com.example.a", "com.example.b"), target.getStringSet("freezeList", null))
    }

    @Test
    fun corruptedOrInvalidJsonIsRejectedWithoutClearingPrefs() {
        val invalidPayloads = listOf(
            "",
            "   ",
            "{not valid json",
            "[]",
            "{\"schemaVersion\": 1}", // missing prefs
            "{\"prefs\": {}}", // missing schemaVersion
            "{\"schemaVersion\": 99, \"prefs\": {}}", // unsupported schemaVersion
            "{\"schemaVersion\": \"1\", \"prefs\": {}}", // wrong schemaVersion type
            "{\"schemaVersion\": 1, \"prefs\": []}", // prefs not object
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": \"raw\"}}", // entry not object
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"unknown\", \"v\": 1}}}", // unknown type
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"bool\", \"v\": \"true\"}}}", // bool mismatch
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"int\", \"v\": 3.14}}}", // fractional int
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"int\", \"v\": 9999999999999}}}", // int overflow
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"long\", \"v\": \"123\"}}}", // long mismatch
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"float\", \"v\": \"1.5\"}}}", // float mismatch
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"string\", \"v\": 42}}}", // string mismatch
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"stringset\", \"v\": [\"ok\", 123]}}}", // non-string in set
            "{\"schemaVersion\": 1, \"prefs\": {\"k\": {\"t\": \"stringset\", \"v\": \"not-array\"}}}",
            "{\"schemaVersion\": 1, \"prefs\": {}} trailing",
        )

        val prefs = InMemoryPrefs(mapOf("keep_me" to "safe", "keep_int" to 77))
        for (bad in invalidPayloads) {
            try {
                SettingsBackup.importIntoPrefs(prefs, bad)
                fail("Expected IllegalArgumentException for payload: $bad")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
            assertEquals("Prefs must not be cleared on invalid JSON: $bad", "safe", prefs.getString("keep_me", null))
            assertEquals("Prefs must not be mutated on invalid JSON: $bad", 77, prefs.getInt("keep_int", 0))
        }
    }
}
