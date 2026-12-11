package com.iptvup.app.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastStreamResolverTest {

    private val base = "https://cdn.example.com/live/master.m3u8"

    @Test
    fun picksH264VariantOverHevc() {
        val playlist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=3840x2160,CODECS="hvc1.2.4.L153.B0,ec-3"
            4k/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"
            hd/index.m3u8
        """.trimIndent()

        assertEquals(
            "https://cdn.example.com/live/hd/index.m3u8",
            CastStreamResolver.pickCompatibleVariant(playlist, base)
        )
    }

    @Test
    fun returnsNullWhenOnlyIncompatibleVariants() {
        val playlist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS="hvc1.2.4.L153.B0,ec-3"
            4k/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,CODECS="hev1.2.4.L150,ac-3"
            4k-b/index.m3u8
        """.trimIndent()

        assertNull(CastStreamResolver.pickCompatibleVariant(playlist, base))
        assertEquals(base, CastStreamResolver.resolveFromPlaylist(base, playlist))
    }

    @Test
    fun picksBestCompatibleVariantByBandwidth() {
        val playlist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,CODECS="avc1.4d401f,mp4a.40.2"
            sd/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,CODECS="avc1.640028,mp4a.40.2"
            hd/index.m3u8
        """.trimIndent()

        assertEquals(
            "https://cdn.example.com/live/hd/index.m3u8",
            CastStreamResolver.pickCompatibleVariant(playlist, base)
        )
    }

    @Test
    fun resolvesRelativePaths() {
        val playlist = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,CODECS="avc1.640028,mp4a.40.2"
            ../hd/index.m3u8
        """.trimIndent()

        assertEquals(
            "https://cdn.example.com/hd/index.m3u8",
            CastStreamResolver.pickCompatibleVariant(playlist, base)
        )
    }

    @Test
    fun ignoresSeparateAudioGroupInAc3() {
        val playlist = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="Español",CODECS="mp4a.40.2"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="ac3",NAME="Español",CODECS="ec-3"
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,CODECS="avc1.640028",AUDIO="ac3"
            hi/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,CODECS="avc1.640028",AUDIO="aac"
            sd/index.m3u8
        """.trimIndent()

        assertEquals(
            "https://cdn.example.com/live/sd/index.m3u8",
            CastStreamResolver.pickCompatibleVariant(playlist, base)
        )
    }

    @Test
    fun mediaPlaylistHasNoVariants() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXTINF:6,
            segment1.ts
        """.trimIndent()

        assertNull(CastStreamResolver.pickCompatibleVariant(playlist, base))
    }

    @Test
    fun parsesQuotedAttributeWithCommas() {
        val attributes = CastStreamResolver.parseAttributes(
            "BANDWIDTH=3000000,CODECS=\"avc1.640028,mp4a.40.2\",AUDIO=\"aac\""
        )
        assertEquals("avc1.640028,mp4a.40.2", attributes["CODECS"])
        assertEquals("aac", attributes["AUDIO"])
        assertEquals("3000000", attributes["BANDWIDTH"])
    }

    @Test
    fun classifiesCodecs() {
        assertTrue(CastStreamResolver.isCompatible("avc1.640028,mp4a.40.2"))
        assertTrue(CastStreamResolver.isCompatible(""))
        assertFalse(CastStreamResolver.isCompatible("hvc1.2.4.L153.B0,mp4a.40.2"))
        assertFalse(CastStreamResolver.isCompatible("avc1.640028,ec-3"))
    }

    @Test
    fun warnsAboutUnsupportedCodecs() {
        assertEquals(
            listOf("HEVC/H.265", "AC-3"),
            CastCodecs.unsupported("video/hevc", "audio/ac3")
        )
        assertEquals(
            listOf("E-AC3"),
            CastCodecs.unsupported("video/avc", "audio/eac3")
        )
        assertTrue(CastCodecs.unsupported("video/avc", "audio/mp4a-latm").isEmpty())
    }
}
