package com.personal.tclsuboverlay

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.regex.Pattern

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

object SubtitleParser {

    fun parseFile(file: File): List<SubtitleCue> {
        val raw = readTextSmart(file)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val ext = file.extension.lowercase(Locale.ROOT)
        return when {
            ext == "smi" || ext == "sami" || raw.contains("<SYNC", ignoreCase = true) -> parseSmi(raw)
            ext == "vtt" || raw.startsWith("WEBVTT") -> parseSrtOrVtt(raw, isVtt = true)
            else -> parseSrtOrVtt(raw, isVtt = false)
        }
    }

    private fun readTextSmart(file: File): String {
        val bytes = file.readBytes()
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return String(bytes, Charsets.UTF_16LE)
            if (b0 == 0xFE && b1 == 0xFF) return String(bytes, Charsets.UTF_16BE)
        }
        try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return try {
                String(bytes, Charset.forName("MS949"))
            } catch (_: Exception) {
                try {
                    String(bytes, Charset.forName("EUC-KR"))
                } catch (_: Exception) {
                    String(bytes, Charsets.UTF_8)
                }
            }
        }
    }

    private fun parseSrtOrVtt(raw: String, isVtt: Boolean): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        val timePattern = Pattern.compile(
            "(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{3})"
        )
        val blocks = raw.split(Regex("\n\\s*\n"))
        for (block in blocks) {
            val lines = block.trim().split("\n")
            if (lines.isEmpty()) continue
            if (isVtt && (lines[0].startsWith("WEBVTT") || lines[0].startsWith("NOTE"))) continue

            var timeIdx = -1
            var matcher: java.util.regex.Matcher? = null
            for (i in lines.indices) {
                val m = timePattern.matcher(lines[i])
                if (m.find()) {
                    timeIdx = i
                    matcher = m
                    break
                }
            }
            if (timeIdx == -1 || matcher == null) continue

            val startMs = toMs(
                matcher.group(1)?.toLongOrNull() ?: 0L,
                matcher.group(2)?.toLongOrNull() ?: 0L,
                matcher.group(3)?.toLongOrNull() ?: 0L,
                matcher.group(4)?.toLongOrNull() ?: 0L
            )
            val endMs = toMs(
                matcher.group(5)?.toLongOrNull() ?: 0L,
                matcher.group(6)?.toLongOrNull() ?: 0L,
                matcher.group(7)?.toLongOrNull() ?: 0L,
                matcher.group(8)?.toLongOrNull() ?: 0L
            )
            val text = cleanText(lines.subList(timeIdx + 1, lines.size).joinToString("\n"))
            if (text.isNotEmpty() && endMs >= startMs) {
                cues.add(SubtitleCue(startMs, maxOf(endMs, startMs + 100L), text))
            }
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseSmi(raw: String): List<SubtitleCue> {
        val syncPattern = Pattern.compile(
            "<SYNC\\s+Start\\s*=\\s*\"?(\\d+)\"?[^>]*>(.*?)(?=<SYNC\\s|</BODY|</SAMI|$)",
            Pattern.CASE_INSENSITIVE or Pattern.DOTALL
        )
        val rawItems = mutableListOf<Pair<Long, String>>()
        val matcher = syncPattern.matcher(raw)
        while (matcher.find()) {
            val startMs = matcher.group(1)?.toLongOrNull() ?: continue
            val body = matcher.group(2) ?: ""
            val cleaned = cleanText(body)
            rawItems.add(startMs to cleaned)
        }
        val cues = mutableListOf<SubtitleCue>()
        for (i in rawItems.indices) {
            val (start, text) = rawItems[i]
            if (text.isEmpty() || text == "&nbsp;" || text.equals("nbsp", ignoreCase = true)) continue
            val nextStart = if (i + 1 < rawItems.size) rawItems[i + 1].first else start + 4000L
            val end = if (nextStart > start) nextStart else start + 3000L
            cues.add(SubtitleCue(start, end, text))
        }
        return cues.sortedBy { it.startMs }
    }

    private fun toMs(h: Long, m: Long, s: Long, ms: Long): Long {
        return ((h * 60L + m) * 60L + s) * 1000L + ms
    }

    private fun cleanText(input: String): String {
        return input
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace(Regex("\\{\\\\[^}]+\\}"), "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    fun formatMs(msInput: Long): String {
        val ms = maxOf(0L, msInput)
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    fun parseTimeInput(input: String): Long? {
        val cleaned = input.trim().replace(".", ":")
        val parts = cleaned.split(":").map { it.trim() }
        return try {
            when (parts.size) {
                1 -> parts[0].toLong() * 1000L
                2 -> (parts[0].toLong() * 60L + parts[1].toLong()) * 1000L
                3 -> ((parts[0].toLong() * 60L + parts[1].toLong()) * 60L + parts[2].toLong()) * 1000L
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
