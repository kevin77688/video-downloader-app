package io.github.kevin77688.uvd.extractor

import java.net.URL

/** Minimal parser for HLS playlists of finished (non-live), unencrypted streams. */
object HlsPlaylist {
    /** A video quality from a master playlist; its sound is one of the [Audio] tracks of [audioGroup]. */
    data class Variant(
        val url: String,
        val width: Int,
        val height: Int,
        val frameRate: Double,
        val bandwidth: Long,
        val codecs: String,
        val audioGroup: String?,
    )

    /** An audio track; [attributes] also holds site-specific ones. */
    data class Audio(val url: String, val group: String, val isDefault: Boolean, val attributes: Map<String, String>)

    class Master(val variants: List<Variant>, val audio: List<Audio>)

    private val attribute = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    fun master(text: String, baseUrl: String): Master {
        val variants = mutableListOf<Variant>()
        val audio = mutableListOf<Audio>()
        var pending: Map<String, String>? = null
        for (line in text.lineSequence().map { it.trim() }) {
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> pending = attributes(line)
                line.startsWith("#EXT-X-MEDIA:") -> {
                    val a = attributes(line)
                    val uri = a["URI"]
                    if (a["TYPE"] == "AUDIO" && uri != null) {
                        audio += Audio(resolve(baseUrl, uri), a["GROUP-ID"].orEmpty(), a["DEFAULT"] == "YES", a)
                    }
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    pending?.let { a ->
                        val size = a["RESOLUTION"].orEmpty().split('x').mapNotNull { it.toIntOrNull() }
                        variants += Variant(
                            url = resolve(baseUrl, line),
                            width = size.getOrElse(0) { 0 },
                            height = size.getOrElse(1) { 0 },
                            frameRate = a["FRAME-RATE"]?.toDoubleOrNull() ?: 0.0,
                            bandwidth = a["BANDWIDTH"]?.toLongOrNull() ?: 0,
                            codecs = a["CODECS"].orEmpty(),
                            audioGroup = a["AUDIO"],
                        )
                    }
                    pending = null
                }
            }
        }
        return Master(variants, audio)
    }

    /**
     * The files of a media playlist in order, or null when they can't simply be joined: the stream is
     * live (no end yet), encrypted, or uses features this parser doesn't know.
     */
    fun parts(text: String, baseUrl: String): List<String>? {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val unsupported = lines.any { line ->
            line.startsWith("#EXT-X-KEY:") && attributes(line)["METHOD"] != "NONE" ||
                line.startsWith("#EXT-X-MAP:") || line.startsWith("#EXT-X-BYTERANGE:") || line == "#EXT-X-DISCONTINUITY"
        }
        if (unsupported || "#EXT-X-ENDLIST" !in lines) return null
        return lines.filterNot { it.startsWith("#") }.map { resolve(baseUrl, it) }.ifEmpty { null }
    }

    private fun attributes(line: String): Map<String, String> =
        attribute.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].removeSurrounding("\"") }

    private fun resolve(base: String, uri: String): String = URL(URL(base), uri).toString()
}
