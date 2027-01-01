package io.github.kevin77688.uvd.extractor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HlsPlaylistTest {
    private val base = "https://example.com/video/master.m3u8"

    @Test
    fun `master playlist lists qualities and audio tracks`() {
        val master = HlsPlaylist.master(
            """
            #EXTM3U
            #EXT-X-MEDIA:URI="https://cdn.example.com/en.m3u8",TYPE=AUDIO,GROUP-ID="a1",NAME="English, original",DEFAULT=YES
            #EXT-X-MEDIA:URI="fr.m3u8",TYPE=AUDIO,GROUP-ID="a1",NAME="French",DEFAULT=NO,X-TAG="abc=="
            #EXT-X-MEDIA:URI="subs.m3u8",TYPE=SUBTITLES,GROUP-ID="s1",NAME="English"
            #EXT-X-STREAM-INF:BANDWIDTH=6281784,CODECS="avc1.64002A,mp4a.40.2",RESOLUTION=1920x1080,FRAME-RATE=59.94,AUDIO="a1"
            1080/index.m3u8
            """.trimIndent(),
            base,
        )
        assertEquals(
            listOf(
                HlsPlaylist.Variant(
                    "https://example.com/video/1080/index.m3u8", 1920, 1080, 59.94, 6281784, "avc1.64002A,mp4a.40.2", "a1",
                ),
            ),
            master.variants,
        )
        assertEquals(listOf("https://cdn.example.com/en.m3u8", "https://example.com/video/fr.m3u8"), master.audio.map { it.url })
        assertEquals(listOf(true, false), master.audio.map { it.isDefault })
        assertEquals("abc==", master.audio[1].attributes["X-TAG"])
    }

    @Test
    fun `media playlist lists its files in order`() {
        val text = "#EXTM3U\n#EXT-X-TARGETDURATION:7\n#EXTINF:5.3,\n0.ts\n#EXTINF:4.1,\n/b/1.ts\n#EXT-X-ENDLIST\n"
        assertEquals(listOf("https://example.com/video/0.ts", "https://example.com/b/1.ts"), HlsPlaylist.parts(text, base))
    }

    @Test
    fun `live and encrypted streams are refused`() {
        assertNull(HlsPlaylist.parts("#EXTM3U\n#EXTINF:5,\n0.ts\n", base))
        assertNull(HlsPlaylist.parts("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:5,\n0.ts\n#EXT-X-ENDLIST", base))
        assertNull(HlsPlaylist.parts("#EXTM3U\n#EXT-X-ENDLIST", base))
    }
}
