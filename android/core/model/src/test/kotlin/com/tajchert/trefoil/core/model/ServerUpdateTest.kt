package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

/** Version order, release tracks, gating and manual commands, checked against T3 Code's own cases. */
class ServerUpdateTest {
    @Test fun releaseChannels() {
        assertEquals("stable", t3ReleaseChannel("0.37.0"))
        assertEquals("nightly", t3ReleaseChannel("0.38.0-nightly.20261218.3"))
        assertEquals("preview", t3ReleaseChannel("0.38.0-preview.20261218.1"))
        assertEquals("A prerelease that is not a dated build is stable", "stable", t3ReleaseChannel("0.38.0-beta.1"))
        assertEquals("stable", t3ReleaseChannel("0.38.0-nightly.2026121.3"))
        assertEquals("stable", t3ReleaseChannel("0.38.0-nightly.20261218.3+build"))
    }

    @Test fun versionsOrderAsSemver() {
        assertEquals(0, compareT3Versions("0.37.0", "0.37.0"))
        assertEquals(-1, compareT3Versions("0.37.0", "0.38.0"))
        assertEquals(1, compareT3Versions("1.0.0", "0.99.99"))
        assertEquals(1, compareT3Versions("0.10.0", "0.9.0"))
        assertEquals("A release is newer than its prerelease", 1, compareT3Versions("0.38.0", "0.38.0-nightly.20261218.1"))
        assertEquals(-1, compareT3Versions("0.38.0-nightly.20261218.1", "0.38.0"))
        assertEquals(-1, compareT3Versions("0.38.0-nightly.20261218.1", "0.38.0-nightly.20261218.2"))
        assertEquals(1, compareT3Versions("0.38.0-nightly.20261219.1", "0.38.0-nightly.20261218.9"))
        assertEquals("Numeric identifiers compare as numbers", 1, compareT3Versions("1.0.0-alpha.10", "1.0.0-alpha.9"))
        assertEquals("Numbers sort before words", -1, compareT3Versions("1.0.0-1", "1.0.0-alpha"))
        assertEquals("Fewer identifiers sort first", -1, compareT3Versions("1.0.0-alpha", "1.0.0-alpha.1"))
        assertEquals("Build metadata is ignored", 0, compareT3Versions("1.2.3+abc", "1.2.3"))
        assertEquals("Short versions pad and a leading v is dropped", 0, compareT3Versions("v1.2", "1.2.0"))
        assertEquals(1, compareT3Versions("0.37.0-nightly.20261218.99999999999999999999", "0.37.0-nightly.20261218.1"))
        assertEquals("Unparsable versions compare as text", -1, compareT3Versions("abc", "abd"))
    }

    @Test fun onlyStableAndNightlyCrossTracks() {
        assertFalse(crossesT3ReleaseTrack("0.37.0", "0.38.0"))
        assertTrue(crossesT3ReleaseTrack("0.37.0", "0.38.0-nightly.20261218.1"))
        assertTrue(crossesT3ReleaseTrack("0.38.0-nightly.20261218.1", "0.38.0"))
        assertFalse(crossesT3ReleaseTrack("0.38.0-preview.20261218.1", "0.38.0"))
        assertFalse(crossesT3ReleaseTrack("0.38.0-nightly.20261218.1", "0.38.0-preview.20261218.1"))
    }

    @Test fun manualCommandsUpdateTheInstalledCopy() {
        assertEquals("npx t3@0.38.0", manualServerUpdateCommand("0.38.0", null))
        assertEquals("npx t3@0.38.0", manualServerUpdateCommand("0.38.0", ServerInstallation("npx")))
        assertEquals("pnpm dlx t3@0.38.0", manualServerUpdateCommand("0.38.0", ServerInstallation("pnpm-dlx")))
        assertEquals("bunx t3@0.38.0", manualServerUpdateCommand("0.38.0", ServerInstallation("bunx")))
        assertEquals("npm install --global --prefix '/opt/t3' t3@0.38.0",
            manualServerUpdateCommand("0.38.0", ServerInstallation("npm-global", prefix = "/opt/t3")))
        assertEquals("""'/home/o'\''brien/.t3/bin/t3' update --base-dir '/home/o'\''brien/.t3' 0.38.0""",
            manualServerUpdateCommand("0.38.0", ServerInstallation("t3-launcher", launcher = "/home/o'brien/.t3/bin/t3", baseDir = "/home/o'brien/.t3")))
        assertEquals("A launcher without its base directory falls back to npx", "npx t3@0.38.0",
            manualServerUpdateCommand("0.38.0", ServerInstallation("t3-launcher", launcher = "/x")))
        assertEquals("An unknown kind falls back to npx", "npx t3@0.38.0", manualServerUpdateCommand("0.38.0", ServerInstallation("brew")))
    }

    @Test fun selfUpdateNeedsAServiceHostMaintainAndNoManagedPolicy() {
        val base = ServerMaintenance("env", "0.37.0", ServerSelfUpdateKind.BootService, desktopAppUpdate = false, progress = true,
            npmReleaseLookup = true, installation = null, updatesManagedBy = null, canMaintain = true)
        assertTrue(base.canSelfUpdate)
        assertTrue(base.copy(selfUpdate = ServerSelfUpdateKind.Respawn).canSelfUpdate)
        assertFalse(base.copy(selfUpdate = ServerSelfUpdateKind.DesktopManaged, desktopAppUpdate = true).canSelfUpdate)
        assertFalse(base.copy(selfUpdate = null).canSelfUpdate)
        assertFalse(base.copy(canMaintain = false).canSelfUpdate)
        assertFalse(base.copy(updatesManagedBy = "Acme").canSelfUpdate)
        assertEquals(ServerSelfUpdateKind.Respawn, ServerSelfUpdateKind.fromWire("respawn"))
        assertNull(ServerSelfUpdateKind.fromWire("desktop-app"))
    }
}
