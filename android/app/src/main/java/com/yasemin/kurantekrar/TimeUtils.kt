package com.yasemin.kurantekrar

import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

object TimeUtils {

    private val URL_REGEX = Regex(
        """(?:https?://)?(?:www\.|m\.|music\.)?(?:youtube\.com/[^\s]+|youtu\.be/[^\s]+)""",
        RegexOption.IGNORE_CASE
    )

    fun extractYoutubeUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val match = URL_REGEX.find(raw.trim()) ?: return null
        val cleaned = match.value.trimEnd('.', ',', ')', ']', '"', '\'')
        return if (cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true)) {
            cleaned
        } else {
            "https://$cleaned"
        }
    }

    fun clampRange(startSec: Long?, endSec: Long?, durationSec: Long): Pair<Long, Long> {
        val dur = max(1L, durationSec)
        val s = (startSec ?: 0L).coerceIn(0L, max(0L, dur - 1L))
        val minEnd = if (dur > 1L) s + 1L else dur
        val e = (endSec ?: dur).coerceIn(minEnd, dur)
        return s to e
    }

    fun formatClock(totalSeconds: Long): String {
        val s = max(0L, totalSeconds)
        val h = s / 3600
        val m = (s % 3600) / 60
        val r = s % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, r)
        } else {
            String.format(Locale.US, "%02d:%02d", m, r)
        }
    }

    fun parseClock(text: String?): Long? {
        if (text == null) return null
        val clean = text.trim()
        if (clean.isEmpty()) return null

        if (clean.all { it.isDigit() }) {
            return clean.toLongOrNull()?.times(60L)
        }

        val parts = clean.split(':').map { it.trim() }
        if (parts.size !in 2..3) return null
        if (parts.any { it.isEmpty() || !it.all { ch -> ch.isDigit() } }) return null

        val nums = parts.map { it.toLongOrNull() ?: return null }
        return if (nums.size == 2) {
            val (m, s) = nums
            if (s >= 60) return null
            m * 60L + s
        } else {
            val (h, m, s) = nums
            if (m >= 60 || s >= 60) return null
            h * 3600L + m * 60L + s
        }
    }

    fun formatTotalDuration(totalSeconds: Long): String? {
        if (totalSeconds <= 0L) return null
        val h = totalSeconds / 3600L
        val m = (totalSeconds % 3600L) / 60L
        val s = totalSeconds % 60L

        if (totalSeconds < 60L) {
            return "$s sn"
        }
        if (h == 0L) {
            val hoursFloat = totalSeconds.toDouble() / 3600.0
            val hrStr = String.format(Locale.US, "%.2f", hoursFloat).replace('.', ',')
            return "$m dk · $hrStr saat"
        }
        if (m == 0L) {
            return "$h saat"
        }
        return "$h saat $m dk"
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 1024L * 1024L) {
            val kb = max(1L, (bytes / 1024.0).roundToLong())
            return "$kb KB"
        }
        if (bytes < 1024L * 1024L * 1024L) {
            val mb = bytes.toDouble() / (1024.0 * 1024.0)
            return "${String.format(Locale.US, "%.1f", mb).replace('.', ',')} MB"
        }
        val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return "${String.format(Locale.US, "%.2f", gb).replace('.', ',')} GB"
    }

    fun sanitizeFilename(title: String?, repeats: Int, ext: String): String {
        val raw = (title ?: "").trim()
            .replace('ı', 'i').replace('İ', 'I')
            .replace('ğ', 'g').replace('Ğ', 'G')
            .replace('ü', 'u').replace('Ü', 'U')
            .replace('ş', 's').replace('Ş', 'S')
            .replace('ö', 'o').replace('Ö', 'O')
            .replace('ç', 'c').replace('Ç', 'C')
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKD)
            .replace(Regex("""[\u0300-\u036f]"""), "")
            .replace(Regex("""[^\w\s-]"""), "")
            .trim()
            .replace(Regex("""\s+"""), "-")
            .take(60)
            .ifEmpty { "kuran" }
        val suffix = if (repeats > 1) "-${repeats}x" else ""
        return "$normalized$suffix.$ext"
    }
}
