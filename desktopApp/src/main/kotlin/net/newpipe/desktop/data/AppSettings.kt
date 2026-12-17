/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.data

import com.russhwolf.settings.Settings
import com.russhwolf.settings.boolean
import com.russhwolf.settings.int
import com.russhwolf.settings.string
import java.nio.file.Path
import net.newpipe.app.Constants.KEY_STREAMING_SERVICE
import net.newpipe.app.theme.Service
import net.newpipe.desktop.download.AudioFormat

/** Settings that only exist in the Windows app. The theme is shared with the common code. */
class AppSettings(settings: Settings) {
    // The common code uses the name as well, to choose its colours
    private var serviceName by settings.string(KEY_STREAMING_SERVICE, Service.YOUTUBE.serviceName)
    var serviceId: Int
        get() = Service.entries.find { it.serviceName == serviceName }?.serviceId ?: 0
        set(value) {
            serviceName = Service.entries.first { it.serviceId == value }.serviceName
        }
    var maxHeight by settings.int("desktop_max_height", 1080)
    var audioOnly by settings.boolean("desktop_audio_only", false)
    var volume by settings.int("desktop_volume", 100)
    var keepHistory by settings.boolean("desktop_keep_history", true)
    var autoplayRelated by settings.boolean("desktop_autoplay_related", false)
    var fastFeed by settings.boolean("desktop_fast_feed", false)

    var musicFormat by settings.string("desktop_music_format", AudioFormat.M4A.name)

    /** Empty for the music folder of Windows. */
    var musicFolder by settings.string("desktop_music_folder", "")

    /** Empty for the language and country of the system. */
    var language by settings.string("desktop_language", "")
    var country by settings.string("desktop_country", "")

    var windowWidth by settings.int("desktop_window_width", 1280)
    var windowHeight by settings.int("desktop_window_height", 800)
    var windowMaximized by settings.boolean("desktop_window_maximized", false)
}

object AppFolder {
    val path: Path = System.getenv("NEWPIPE_DATA")?.let { Path.of(it) }
        ?: System.getenv("LOCALAPPDATA")?.let { Path.of(it, "NewPipe") }
        ?: Path.of(System.getProperty("user.home"), ".newpipe")
}
