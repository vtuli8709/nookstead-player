package com.vtuli8709.nookstead.core.update

/**
 * Compares dotted version names ("1.0.3", "1.0.3-beta", "12"): numeric parts
 * compare as numbers, a missing part counts as 0, and a suffix makes a version
 * older than the plain one ("1.0.3-beta" < "1.0.3").
 */
object Version {
    /** Negative when [a] is older, 0 when equal, positive when newer. */
    fun compare(a: String, b: String): Int {
        val left = parse(a)
        val right = parse(b)
        val parts = maxOf(left.numbers.size, right.numbers.size)
        for (index in 0 until parts) {
            val l = left.numbers.getOrElse(index) { 0 }
            val r = right.numbers.getOrElse(index) { 0 }
            if (l != r) return l.compareTo(r)
        }
        // Same numbers: a version with a suffix ("-beta") is older.
        return when {
            left.suffix.isEmpty() && right.suffix.isEmpty() -> 0
            left.suffix.isEmpty() -> 1
            right.suffix.isEmpty() -> -1
            else -> left.suffix.compareTo(right.suffix)
        }
    }

    fun isNewer(candidate: String, current: String): Boolean = compare(candidate, current) > 0

    private data class Parsed(val numbers: List<Int>, val suffix: String)

    private fun parse(raw: String): Parsed {
        val clean = raw.trim().removePrefix("v").removePrefix("V")
        val cut = clean.indexOfFirst { it == '-' || it == '+' }
        val numeric = if (cut >= 0) clean.substring(0, cut) else clean
        val suffix = if (cut >= 0) clean.substring(cut + 1) else ""
        val numbers = numeric.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        return Parsed(numbers, suffix)
    }
}
