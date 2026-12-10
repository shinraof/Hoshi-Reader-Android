package moe.antimony.hoshi.features.gsm

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

internal object GsmProtocol {
    const val SyncChunkSize = 20_000
    const val OverlapDedupThreshold = 0.8

    private val HexChars = "0123456789abcdef".toCharArray()

    fun bookUuid(bookFolder: String): String {
        val nfc = Normalizer.normalize(bookFolder, Normalizer.Form.NFC)
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update("hoshi-gsm:".toByteArray(Charsets.UTF_8))
            update(nfc.toByteArray(Charsets.UTF_8))
        }.digest()
        val bytes = digest.copyOf(16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x50).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        return buildString(36) {
            for (i in 0 until 16) {
                if (i == 4 || i == 6 || i == 8 || i == 10) append('-')
                val v = bytes[i].toInt() and 0xff
                append(HexChars[v ushr 4])
                append(HexChars[v and 0x0f])
            }
        }
    }

    fun givenIdentifier(spine: Int, startChar: Int, endChar: Int, cycle: Int): String =
        if (cycle <= 1) {
            "$spine:$startChar-$endChar"
        } else {
            "$spine:$startChar-$endChar:r$cycle"
        }

    fun cleanLineText(text: String): String {
        val out = StringBuilder(text.length)
        var prevSpace = false
        for (ch in text) {
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
                if (!prevSpace) {
                    out.append(' ')
                    prevSpace = true
                }
            } else {
                out.append(ch)
                prevSpace = false
            }
        }
        return out.toString().trim { Character.isWhitespace(it) || it == '\u00A0' || it == '\uFEFF' }
    }

    fun cleanBookTitle(title: String): String =
        cleanLineText(title).ifEmpty { "Untitled" }

    fun computeBatchTimestamps(
        blocks: List<GsmCapturedBlock>,
        activeDwellSecs: Double,
        leaveTs: Double,
        prevMaxTs: Double?,
    ): List<Double> {
        if (blocks.isEmpty() || !leaveTs.isFinite()) {
            return emptyList()
        }

        val charCounts = blocks.map { block ->
            val cleaned = cleanLineText(block.text)
            cleaned.codePointCount(0, cleaned.length)
        }
        val totalChars = charCounts.sum()
        if (totalChars == 0) {
            return emptyList()
        }

        val dwell = if (activeDwellSecs.isFinite()) max(0.0, activeDwellSecs) else 0.0

        // Rapid-flip skip guard: prevent skipped front-matter or illustration pages from being recorded.
        if (dwell < 0.25 || (dwell < 0.5 && totalChars >= 20)) {
            return emptyList()
        }

        val hardCap = 180.0
        val charCap = totalChars.toDouble() / 0.5
        val clampedDwell = min(min(dwell, hardCap), charCap)

        val rawStart = leaveTs - clampedDwell
        val prev = prevMaxTs?.takeIf { it.isFinite() }
        val minStart = prev?.let { it + 0.001 } ?: rawStart
        val (startTs, endTs) = if (minStart < leaveTs) {
            max(rawStart, minStart) to leaveTs
        } else {
            minStart to (minStart + blocks.size.coerceAtLeast(1).toDouble() * 0.001)
        }

        val span = max(0.0, endTs - startTs)
        val out = ArrayList<Double>(blocks.size)
        var cumChars = 0
        var lastTs = prev
        for (count in charCounts) {
            cumChars += count
            val ratio = cumChars.toDouble() / totalChars.toDouble()
            var ts = startTs + span * ratio
            val prevTs = lastTs
            if (prevTs != null && ts < prevTs + 0.001) {
                ts = prevTs + 0.001
            }
            lastTs = ts
            out.add(ts)
        }
        return out
    }

    fun overlapRatio(startChar: Int, endChar: Int, existing: List<IntRange>): Double {
        val len = endChar - startChar
        if (len <= 0) return 0.0
        val clipped = ArrayList<IntRange>(existing.size)
        for (span in existing) {
            val lo = max(span.first, startChar)
            val hi = min(span.last, endChar)
            if (hi > lo) {
                clipped.add(lo..hi)
            }
        }
        if (clipped.isEmpty()) return 0.0
        clipped.sortWith(compareBy<IntRange>({ it.first }, { it.last }))
        var covered = 0L
        var curS = clipped[0].first
        var curE = clipped[0].last
        for (i in 1 until clipped.size) {
            val s = clipped[i].first
            val e = clipped[i].last
            if (s <= curE) {
                curE = max(curE, e)
            } else {
                covered += (curE - curS).toLong()
                curS = s
                curE = e
            }
        }
        covered += (curE - curS).toLong()
        return covered.toDouble() / len.toDouble()
    }

    private fun csvEscape(field: String): String {
        val needsQuotes = field.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuotes) return field
        return buildString(field.length + 2) {
            append('"')
            for (ch in field) {
                if (ch == '"') append('"')
                append(ch)
            }
            append('"')
        }
    }

    fun formatExstaticCsv(rows: List<GsmCsvRow>): String = buildString {
        append("uuid,given_identifier,name,line,time\n")
        for (row in rows) {
            append(csvEscape(row.uuid))
            append(',')
            append(csvEscape(row.givenIdentifier))
            append(',')
            append(csvEscape(row.name))
            append(',')
            append(csvEscape(row.line))
            append(',')
            append(String.format(Locale.US, "%.3f", row.time))
            append('\n')
        }
    }
}
