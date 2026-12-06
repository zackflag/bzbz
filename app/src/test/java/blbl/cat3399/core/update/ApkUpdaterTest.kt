package blbl.cat3399.core.update

import blbl.cat3399.core.prefs.AppPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkUpdaterTest {
    @Test
    fun isRemoteNewer_should_prefer_versionCode_when_positive_and_distinct() {
        assertTrue(
            ApkUpdater.isRemoteNewer(
                remoteVersionCode = 10001,
                remoteVersionName = "1.0.1",
                currentVersionCode = 10000,
                currentVersionName = "1.0.0",
            ),
        )
        assertFalse(
            ApkUpdater.isRemoteNewer(
                remoteVersionCode = 10000,
                remoteVersionName = "1.0.0",
                currentVersionCode = 10000,
                currentVersionName = "1.0.0",
            ),
        )
        assertFalse(
            ApkUpdater.isRemoteNewer(
                remoteVersionCode = 9999,
                remoteVersionName = "1.0.1",
                currentVersionCode = 10000,
                currentVersionName = "1.0.0",
            ),
        )
    }

    @Test
    fun isRemoteNewer_should_handle_same_versionCode_semver_and_suffix() {
        assertTrue(
            ApkUpdater.isRemoteNewer(
                remoteVersionCode = 10000,
                remoteVersionName = "1.0.0",
                currentVersionCode = 10000,
                currentVersionName = "1.0.0-beta.1",
            ),
        )
        assertFalse(
            ApkUpdater.isRemoteNewer(
                remoteVersionCode = 10000,
                remoteVersionName = "1.0.0-beta.1",
                currentVersionCode = 10000,
                currentVersionName = "1.0.0",
            ),
        )
        assertTrue(
            ApkUpdater.isRemoteNewer(
                remoteVersionCode = 10001,
                remoteVersionName = "1.0.1-hotfix.2",
                currentVersionCode = 10001,
                currentVersionName = "1.0.1-hotfix.1",
            ),
        )
    }

    @Test
    fun normalizeUpdateServerBaseUrl_should_preserve_host_and_port() {
        assertEquals(
            "http://47.100.78.241:8181",
            AppPrefs.normalizeUpdateServerBaseUrl("  http://47.100.78.241:8181/  "),
        )
        assertEquals(
            "https://updates.example.com",
            AppPrefs.normalizeUpdateServerBaseUrl("https://updates.example.com/"),
        )
        assertNull(AppPrefs.normalizeUpdateServerBaseUrl(""))
        assertNull(AppPrefs.normalizeUpdateServerBaseUrl("47.100.78.241:8181"))
        assertNull(AppPrefs.normalizeUpdateServerBaseUrl("http://47.100.78.241:8181/api?x=1"))
    }
}
