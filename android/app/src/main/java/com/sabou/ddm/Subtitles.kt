package com.sabou.ddm

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)

/**
 * Clean SRT / WebVTT / ASS subtitle parser with automatic UTF-8 & Windows-1256
 * (Arabic) decoding so Arabic subtitle files render cleanly without mojibake.
 */
object Subtitles {
    private val HTML_TAGS = Regex("<[^>]+>")
    private val ASS_TAGS = Regex("\\{[^}]*\\}")
    private val TIME_LINE = Regex(
        """(\d{1,2}:)?(\d{1,2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}:)?(\d{1,2}):(\d{2})[,.](\d{1,3})"""
    )

    fun loadFromFile(file: File): List<SubtitleCue> {
        if (!file.isFile) return emptyList()
        return try {
            parse(decodeSmart(file.readBytes()))
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun loadFromUri(ctx: Context, uri: Uri): List<SubtitleCue> = try {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return emptyList()
        parse(decodeSmart(bytes))
    } catch (_: Exception) {
        emptyList()
    }

    /** Auto-discover a sibling .srt / .vtt / .ass file matching the video basename. */
    fun findSibling(videoPath: String?): File? {
        if (videoPath.isNullOrBlank()) return null
        val vf = File(videoPath)
        val dir = vf.parentFile ?: return null
        val base = vf.nameWithoutExtension
        for (ext in listOf("srt", "vtt", "ass", "ssa", "ar.srt", "en.srt")) {
            val f = File(dir, "$base.$ext")
            if (f.isFile) return f
        }
        return null
    }

    /** Binary search active cue at [positionMs] adjusted by [offsetMs]. */
    fun cueAt(cues: List<SubtitleCue>, positionMs: Long, offsetMs: Long = 0L): String? {
        if (cues.isEmpty()) return null
        val t = positionMs - offsetMs
        var lo = 0
        var hi = cues.lastIndex
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= t) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (ans < 0) return null
        // Check ans and a couple nearby overlapping cues
        val active = mutableListOf<String>()
        val startCheck = (ans - 2).coerceAtLeast(0)
        for (i in startCheck..ans) {
            val c = cues[i]
            if (t in c.startMs..c.endMs) active += c.text
        }
        return if (active.isEmpty()) null else active.joinToString("\n")
    }

    private fun decodeSmart(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            try {
                String(bytes, Charset.forName("windows-1256"))
            } catch (_: Exception) {
                String(bytes, Charsets.ISO_8859_1)
            }
        }
    }

    fun parse(raw: String): List<SubtitleCue> {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        if (text.contains("[Events]") && text.contains("Dialogue:")) {
            return parseAss(text)
        }
        val cues = mutableListOf<SubtitleCue>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size) {
            val m = TIME_LINE.find(lines[i])
            if (m != null) {
                val start = toMs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                val end = toMs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
                i++
                val body = mutableListOf<String>()
                while (i < lines.size && lines[i].isNotBlank()) {
                    body += lines[i].trim()
                    i++
                }
                val clean = body.joinToString("\n")
                    .replace(HTML_TAGS, "")
                    .replace(ASS_TAGS, "")
                    .trim()
                if (clean.isNotEmpty() && end > start) {
                    cues += SubtitleCue(start, end, clean)
                }
            } else {
                i++
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseAss(text: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        for (line in text.lineSequence()) {
            if (!line.startsWith("Dialogue:")) continue
            val parts = line.substringAfter("Dialogue:").split(',', limit = 10)
            if (parts.size < 10) continue
            val start = parseAssTime(parts[1].trim())
            val end = parseAssTime(parts[2].trim())
            val body = parts[9]
                .replace(ASS_TAGS, "")
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
                .trim()
            if (body.isNotEmpty() && end > start) {
                cues += SubtitleCue(start, end, body)
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseAssTime(s: String): Long {
        val p = s.split(':', '.')
        if (p.size < 4) return 0L
        val h = p[0].toLongOrNull() ?: 0L
        val m = p[1].toLongOrNull() ?: 0L
        val sec = p[2].toLongOrNull() ?: 0L
        val cs = p[3].padEnd(2, '0').take(2).toLongOrNull() ?: 0L
        return ((h * 3600L + m * 60L + sec) * 1000L) + cs * 10L
    }

    private fun toMs(hStr: String, mStr: String, sStr: String, msStr: String): Long {
        val h = hStr.removeSuffix(":").toLongOrNull() ?: 0L
        val m = mStr.toLongOrNull() ?: 0L
        val s = sStr.toLongOrNull() ?: 0L
        val ms = msStr.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return ((h * 3600L + m * 60L + s) * 1000L) + ms
    }
}
