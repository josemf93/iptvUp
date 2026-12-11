package com.iptvup.app.cast

import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * El receptor de Chromecast usa un reproductor propio que, en la mayoría de TVs y
 * dispositivos Cast, no decodifica HEVC (H.265) ni audio AC-3/E-AC3.
 *
 * Muchos proveedores publican un master HLS con varias calidades; aquí se elige la
 * mejor variante H.264/AAC para enviar esa URL a la TV en lugar del master completo.
 */
object CastStreamResolver {

    private const val MAX_ATTRIBUTE_CHARS = 4000
    private const val MAX_CACHE_ENTRIES = 64

    private val BAD_VIDEO = listOf("hvc1", "hev1", "dvh1", "dvhe", "av01")
    private val BAD_AUDIO = listOf("ac-3", "ec-3", "ac3", "eac3", "ac-4", "ac4", "dts")

    private val cache = ConcurrentHashMap<String, String>()

    /** Devuelve false si los códecs declarados no son reproducibles por el receptor. */
    fun isCompatible(codecs: String): Boolean {
        val value = codecs.lowercase()
        if (value.isBlank()) return true
        if (BAD_VIDEO.any { value.contains(it) }) return false
        if (BAD_AUDIO.any { value.contains(it) }) return false
        return true
    }

    /**
     * Dado el texto de un master HLS, devuelve la URL de la mejor variante compatible
     * o null si no es un master o no hay ninguna variante compatible.
     */
    fun pickCompatibleVariant(playlist: String, baseUrl: String): String? {
        if (!playlist.contains("#EXT-X-STREAM-INF", ignoreCase = true)) return null
        val lines = playlist.lineSequence().map { it.trim() }.toList()
        val audioCodecs = audioGroups(lines)
        var bestBandwidth = -1L
        var bestUri: String? = null
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                val attributes = parseAttributes(
                    line.substringAfter(':', "").take(MAX_ATTRIBUTE_CHARS)
                )
                val codecs = attributes["CODECS"].orEmpty()
                val audioGroup = attributes["AUDIO"]
                val audioCompatible = audioGroup == null ||
                    isCompatible(audioCodecs[audioGroup].orEmpty())
                var next = index + 1
                while (next < lines.size && (lines[next].isEmpty() || lines[next].startsWith("#"))) {
                    next++
                }
                val uri = lines.getOrNull(next)
                val bandwidth = attributes["BANDWIDTH"]?.toLongOrNull() ?: 0L
                if (uri != null && isCompatible(codecs) && audioCompatible) {
                    if (bandwidth > bestBandwidth) {
                        bestBandwidth = bandwidth
                        bestUri = uri
                    }
                }
                index = next
            }
            index++
        }
        val chosen = bestUri ?: return null
        return resolveUrl(baseUrl, chosen)
    }

    /** Elige la URL que se enviará a la TV. Devuelve [url] si no hay nada mejor. */
    fun resolveFromPlaylist(url: String, playlist: String): String {
        val chosen = pickCompatibleVariant(playlist, url) ?: return url
        return chosen
    }

    fun cachedResolved(url: String): String? = cache[url]

    fun cacheResolved(url: String, resolved: String) {
        if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
        cache[url] = resolved
    }

    private fun audioGroups(lines: List<String>): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (line in lines) {
            if (!line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) continue
            val attributes = parseAttributes(
                line.substringAfter(':', "").take(MAX_ATTRIBUTE_CHARS)
            )
            if (!attributes["TYPE"].equals("AUDIO", ignoreCase = true)) continue
            val group = attributes["GROUP-ID"] ?: continue
            result[group] = attributes["CODECS"].orEmpty()
        }
        return result
    }

    private fun resolveUrl(baseUrl: String, relative: String): String = runCatching {
        URI(baseUrl).resolve(relative).toString()
    }.getOrDefault(relative)

    /**
     * Lee atributos `CLAVE=valor,CLAVE="valor,con,comas"` respetando las comillas.
     */
    internal fun parseAttributes(raw: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var index = 0
        while (index < raw.length) {
            val equals = raw.indexOf('=', index)
            if (equals < 0) break
            val key = raw.substring(index, equals).trim().trimStart(',').trim().uppercase()
            var cursor = equals + 1
            while (cursor < raw.length && raw[cursor] == ' ') cursor++
            val value: String
            if (cursor < raw.length && raw[cursor] == '"') {
                val end = raw.indexOf('"', cursor + 1).let { if (it < 0) raw.length else it }
                value = raw.substring(cursor + 1, end)
                index = raw.indexOf(',', end).let { if (it < 0) raw.length else it + 1 }
            } else {
                val end = raw.indexOf(',', cursor).let { if (it < 0) raw.length else it }
                value = raw.substring(cursor, end).trim()
                index = if (end < raw.length) end + 1 else raw.length
            }
            if (key.isNotEmpty()) result[key] = value
        }
        return result
    }
}
