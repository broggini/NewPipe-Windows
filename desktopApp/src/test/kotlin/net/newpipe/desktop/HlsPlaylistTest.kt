/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.newpipe.desktop.player.HlsPlaylist
import net.newpipe.desktop.player.reachablePosition

class HlsPlaylistTest {
    private val playlist = HlsPlaylist.parse(
        """
        #EXTM3U
        #EXT-X-INDEPENDENT-SEGMENTS
        #EXT-X-MEDIA:URI="low.m3u8",TYPE=AUDIO,GROUP-ID="1",NAME="Default",DEFAULT=YES
        #EXT-X-MEDIA:URI="dubbed.m3u8",TYPE=AUDIO,GROUP-ID="2",NAME="German",DEFAULT=YES
        #EXT-X-MEDIA:URI="/audio/high.m3u8",TYPE=AUDIO,GROUP-ID="2",NAME="English original",DEFAULT=NO
        #EXT-X-STREAM-INF:BANDWIDTH=100,CODECS="avc1.4D400C,mp4a.40.5",RESOLUTION=256x144,FRAME-RATE=15,AUDIO="1",CLOSED-CAPTIONS=NONE
        small.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=900,CODECS="avc1.64002A,mp4a.40.2",RESOLUTION=1920x1080,FRAME-RATE=59.94,VIDEO-RANGE=SDR,AUDIO="2",SUBTITLES="subs"
        https://cdn.example.org/large.m3u8
        """.trimIndent(),
        "https://example.org/video/main.m3u8"
    )

    @Test
    fun onlyTheChosenVariantIsLeft() {
        val large = playlist.variants.single { it.height == 1080 }
        assertEquals(59, large.fps)
        val text = playlist.only(large)
        assertTrue("https://cdn.example.org/large.m3u8" in text)
        assertTrue("URI=\"https://example.org/audio/high.m3u8\"" in text)
        assertFalse("small.m3u8" in text)
        assertFalse("dubbed" in text)
        assertFalse("SUBTITLES" in text)
    }

    @Test
    fun theBestSoundIsFound() = assertEquals("https://example.org/audio/high.m3u8", playlist.audioUrl())

    @Test
    fun jumpsLeadIntoTheWantedDirection() {
        val starts = HlsPlaylist.segmentStarts(
            "#EXTM3U\n#EXT-X-TARGETDURATION:8\n#EXTINF:7.5,\na.ts\n#EXTINF:6.25,title\nb.ts\n#EXTINF:8,\nc.ts"
        )
        assertEquals(listOf(0L, 7500L, 13750L), starts)
        assertEquals(7500, reachablePosition(starts, current = 1000, target = 6000))
        assertEquals(7500, reachablePosition(starts, current = 1000, target = 3000))
        assertEquals(7500, reachablePosition(starts, current = 14000, target = 9000))
        assertEquals(0, reachablePosition(starts, current = 3000, target = 1000))
        assertNull(reachablePosition(starts, current = 15000, target = 20000))
        assertEquals(6000, reachablePosition(emptyList(), current = 1000, target = 6000))
    }

    @Test
    fun otherTextHasNoVariants() =
        assertTrue(HlsPlaylist.parse("<html></html>", "https://example.org/").variants.isEmpty())
}
