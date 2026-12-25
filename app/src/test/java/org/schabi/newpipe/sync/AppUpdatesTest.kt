/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.sync

import com.grack.nanojson.JsonParser
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AppUpdatesTest {
    private val base = "https://github.com/broggini/NewPipe-Windows/releases/download"

    private fun release(
        tag: String,
        files: List<String> = listOf("NewPipe-Sync.apk", "NewPipe-Sync.json"),
        prerelease: Boolean = false,
        source: String = base
    ): String {
        val assets = files.joinToString {
            """{"name": "$it", "browser_download_url": "$source/$tag/$it"}"""
        }
        return """{"tag_name": "$tag", "draft": false, "prerelease": $prerelease, "assets": [$assets]}"""
    }

    private fun newest(vararg releases: String) =
        AppUpdates.findNewest(JsonParser.array().from(releases.joinToString(",", "[", "]")))

    @Test
    fun `The newest Android release is found among those of the Windows app`() {
        val files = newest(
            release("windows-v9", listOf("NewPipe-Windows.zip")),
            release("android-v2"),
            release("android-v1")
        )
        assertEquals("$base/android-v2/NewPipe-Sync.apk", files?.apkUrl)
        assertEquals("$base/android-v2/NewPipe-Sync.json", files?.infoUrl)
    }

    @Test
    fun `Incomplete and preliminary releases are skipped`() {
        val files = newest(
            release("android-v4", prerelease = true),
            release("android-v3", listOf("NewPipe-Sync.apk")),
            release("android-v2")
        )
        assertEquals("$base/android-v2/NewPipe-Sync.apk", files?.apkUrl)
    }

    @Test
    fun `Files from elsewhere are not used`() {
        assertNull(newest(release("android-v1", source = "https://example.com")))
    }

    @Test
    fun `No release is not an error`() {
        assertNull(newest())
    }

    @Test
    fun `The version is read`() {
        val sha256 = "ab".repeat(32)
        val version = AppUpdates.parseVersion(
            JsonParser.`object`().from("""{"versionCode": 12488, "sha256": "$sha256"}""")
        )
        assertEquals(12488, version.code)
        assertEquals(sha256, version.sha256)
    }

    @Test
    fun `An invalid version is refused`() {
        for (json in listOf("{}", """{"versionCode": 5}""", """{"versionCode": 5, "sha256": "x"}""")) {
            assertThrows(IOException::class.java) {
                AppUpdates.parseVersion(JsonParser.`object`().from(json))
            }
        }
    }
}
