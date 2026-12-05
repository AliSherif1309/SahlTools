package com.sahl.tools

import android.os.PersistableBundle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreezerTest {

    private class FakeDialogInfo

    @Suppress("unused")
    private class FakePackageManagerApi30 {
        fun setPackagesSuspendedAsUser(
            packageNames: Array<String>,
            suspended: Boolean,
            appExtras: PersistableBundle?,
            launcherExtras: PersistableBundle?,
            dialogInfo: FakeDialogInfo?,
            callingPackage: String,
            userId: Int
        ): Array<String> = emptyArray()
    }

    @Suppress("unused")
    private class FakePackageManagerApi34 {
        fun setPackagesSuspendedAsUser(
            packageNames: Array<String>,
            suspended: Boolean,
            appExtras: PersistableBundle?,
            launcherExtras: PersistableBundle?,
            dialogInfo: FakeDialogInfo?,
            flags: Int,
            suspendingPackage: String,
            suspendingUserId: Int,
            targetUserId: Int
        ): Array<String> = emptyArray()
    }

    @Suppress("unused")
    private class FakePackageManagerUnsupported {
        fun setPackagesSuspendedAsUser(packageNames: Array<String>, suspended: Boolean): Array<String> = emptyArray()
    }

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

    @Test
    fun resolvesApi30To33SevenArgSignature() {
        val dialog = FakeDialogInfo()
        val resolved = Freezer.resolveSetPackagesSuspendedCall(
            methods = FakePackageManagerApi30::class.java.methods,
            suspendDialogInfoClass = FakeDialogInfo::class.java,
            pkg = "com.example.app",
            suspended = true,
            dialogInfo = dialog,
            callingPackage = "com.android.shell",
            userId = 0
        )
        assertNotNull(resolved)
        val (method, args) = resolved!!
        assertEquals(7, method.parameterCount)
        assertEquals(7, args.size)
        assertArrayEquals(arrayOf("com.example.app"), args[0] as Array<*>)
        assertEquals(true, args[1])
        assertNull(args[2])
        assertNull(args[3])
        assertEquals(dialog, args[4])
        assertEquals("com.android.shell", args[5])
        assertEquals(0, args[6])
    }

    @Test
    fun resolvesApi34PlusNineArgSignature() {
        val resolved = Freezer.resolveSetPackagesSuspendedCall(
            methods = FakePackageManagerApi34::class.java.methods,
            suspendDialogInfoClass = FakeDialogInfo::class.java,
            pkg = "com.example.app",
            suspended = false,
            dialogInfo = null,
            callingPackage = "android",
            userId = 10
        )
        assertNotNull(resolved)
        val (method, args) = resolved!!
        assertEquals(9, method.parameterCount)
        assertEquals(9, args.size)
        assertArrayEquals(arrayOf("com.example.app"), args[0] as Array<*>)
        assertEquals(false, args[1])
        assertNull(args[2])
        assertNull(args[3])
        assertNull(args[4])
        assertEquals(0, args[5])
        assertEquals("android", args[6])
        assertEquals(10, args[7])
        assertEquals(10, args[8])
    }

    @Test
    fun unsupportedSignatureReturnsNull() {
        val resolved = Freezer.resolveSetPackagesSuspendedCall(
            methods = FakePackageManagerUnsupported::class.java.methods,
            suspendDialogInfoClass = FakeDialogInfo::class.java,
            pkg = "com.example.app",
            suspended = true,
            dialogInfo = FakeDialogInfo(),
            callingPackage = "com.android.shell",
            userId = 0
        )
        assertNull(resolved)
    }

    @Test
    fun suspendCallResultEvaluationChecksFailedArray() {
        assertTrue(Freezer.isSuspendCallSucceeded(emptyArray<String>(), "com.example.app"))
        assertTrue(Freezer.isSuspendCallSucceeded(arrayOf("com.other.app"), "com.example.app"))
        assertFalse(Freezer.isSuspendCallSucceeded(arrayOf("com.example.app"), "com.example.app"))
        assertFalse(Freezer.isSuspendCallSucceeded(null, "com.example.app"))
    }
}
