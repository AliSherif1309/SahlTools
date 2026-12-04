package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FreezerTest {

    @Test
    fun freezeModeFromPrefMapsAllModes() {
        assertEquals(FreezeMode.DISABLE, FreezeMode.fromPref(null))
        assertEquals(FreezeMode.DISABLE, FreezeMode.fromPref("disable"))
        assertEquals(FreezeMode.DISABLE, FreezeMode.fromPref("unknown"))
        assertEquals(FreezeMode.SUSPEND, FreezeMode.fromPref("suspend"))
        assertEquals(FreezeMode.RESTRICT_BG, FreezeMode.fromPref("restrict_bg"))
    }

    @Test
    fun freezeCommandsRespectProtectedPackages() {
        for (pkg in listOf("com.android.systemui", "com.sahl.tools", "moe.shizuku.privileged.api", "")) {
            assertTrue(Freezer.freezeCommands(pkg, FreezeMode.DISABLE).isEmpty())
            assertTrue(Freezer.freezeCommands(pkg, FreezeMode.SUSPEND).isEmpty())
            assertTrue(Freezer.freezeCommands(pkg, FreezeMode.RESTRICT_BG).isEmpty())
        }
    }

    @Test
    fun freezeCommandsForRestrictBgMatchExpectedShellCommands() {
        val cmds = Freezer.freezeCommands("com.example.app", FreezeMode.RESTRICT_BG)
        assertEquals(
            listOf(
                "cmd appops set com.example.app RUN_ANY_IN_BACKGROUND ignore",
                "cmd appops set com.example.app RUN_IN_BACKGROUND ignore",
                "am force-stop com.example.app"
            ),
            cmds
        )
    }

    @Test
    fun unfreezeCommandsResetAppopsAndReenable() {
        val cmds = Freezer.unfreezeCommands("com.example.app", includePmEnableUnsuspend = true)
        assertEquals(
            listOf(
                "cmd appops set com.example.app RUN_ANY_IN_BACKGROUND allow",
                "cmd appops set com.example.app RUN_IN_BACKGROUND allow",
                "pm enable com.example.app",
                "pm unsuspend --user 0 com.example.app"
            ),
            cmds
        )
    }
}
