package com.iptvup.app.cast

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks

/** Códecs del canal en reproducción, para saber si el receptor de Chromecast los admite. */
data class CastCodecInfo(
    val videoMime: String?,
    val audioMime: String?,
    val videoCodecs: String?,
    val audioCodecs: String?
) {
    val label: String
        get() = listOfNotNull(
            videoMime?.let(CastCodecs::mimeLabel),
            audioMime?.let(CastCodecs::mimeLabel)
        ).joinToString(" + ")

    val warnings: List<String>
        get() = CastCodecs.unsupported(videoMime, audioMime)
}

object CastCodecs {

    private val UNSUPPORTED_VIDEO = setOf("video/hevc", "video/av01")
    private val UNSUPPORTED_AUDIO = setOf(
        "audio/ac3",
        "audio/eac3",
        "audio/ac4",
        "audio/vnd.dts",
        "audio/vnd.dts.hd"
    )

    /** Códecs seleccionados actualmente por ExoPlayer. Null mientras no hay pistas. */
    fun inspect(tracks: Tracks): CastCodecInfo? {
        var videoMime: String? = null
        var videoCodecs: String? = null
        var audioMime: String? = null
        var audioCodecs: String? = null
        for (group in tracks.groups) {
            if (!group.isSelected) continue
            for (index in 0 until group.length) {
                if (!group.isTrackSelected(index)) continue
                val format = group.getTrackFormat(index)
                val mime = format.sampleMimeType ?: continue
                when (MimeTypes.getTrackType(mime)) {
                    C.TRACK_TYPE_VIDEO -> if (videoMime == null) {
                        videoMime = mime
                        videoCodecs = format.codecs
                    }

                    C.TRACK_TYPE_AUDIO -> if (audioMime == null) {
                        audioMime = mime
                        audioCodecs = format.codecs
                    }
                }
            }
        }
        if (videoMime == null && audioMime == null) return null
        return CastCodecInfo(videoMime, audioMime, videoCodecs, audioCodecs)
    }

    fun unsupported(videoMime: String?, audioMime: String?): List<String> = buildList {
        if (videoMime != null && videoMime in UNSUPPORTED_VIDEO) add(mimeLabel(videoMime))
        if (audioMime != null && audioMime in UNSUPPORTED_AUDIO) add(mimeLabel(audioMime))
    }

    fun mimeLabel(mime: String): String = when (mime.lowercase()) {
        "video/hevc" -> "HEVC/H.265"
        "video/av01" -> "AV1"
        "audio/ac3" -> "AC-3"
        "audio/eac3" -> "E-AC3"
        "audio/ac4" -> "AC-4"
        "audio/vnd.dts" -> "DTS"
        "audio/vnd.dts.hd" -> "DTS-HD"
        "video/avc" -> "H.264"
        "audio/mp4a-latm" -> "AAC"
        else -> mime.substringAfter('/').uppercase()
    }
}
