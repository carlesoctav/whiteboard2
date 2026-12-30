package com.whiteboard2.db

/**
 * The order of the items in a note. A rank is a text of `0-9a-z`, and the items are sorted by it as text, so an
 * item can go between any two others without a change to them: between "i" and "j" there is "ii".
 *
 * A rank never ends in "0", since nothing fits between "a" and "a0".
 */
object Rank {
    private const val DIGITS = "0123456789abcdefghijklmnopqrstuvwxyz"

    /** A rank after [low] and before [high]. Null for the start and the end of the note. */
    fun between(low: String?, high: String?): String {
        low?.let(::check)
        high?.let(::check)
        require(low == null || high == null || low < high) { "No rank fits between '$low' and '$high'" }
        // At the end the next digit is enough. The middle would use up the digits, and make the ranks long.
        val atEnd = low != null && high == null
        val rank = StringBuilder()
        var limit = high
        var i = 0
        while (true) {
            val a = low?.getOrNull(i)?.let(DIGITS::indexOf) ?: 0
            val b = if (limit == null) DIGITS.length else limit.getOrNull(i)?.let(DIGITS::indexOf) ?: 0
            i += 1
            if (a == b) {
                rank.append(DIGITS[a])
                continue
            }
            val middle = if (atEnd && a + 1 < DIGITS.length) a + 1 else (a + b) / 2
            if (middle > a) return rank.append(DIGITS[middle]).toString()
            rank.append(DIGITS[a])
            limit = null // Smaller than [high] already, whatever follows.
        }
    }

    /** For the numbers that version 2 had, from 0. In the same order, with room between them. */
    fun ofPosition(position: Int): String {
        val number = position.coerceIn(0, 36 * 36 * 36 - 1)
        return "${DIGITS[number / 1296]}${DIGITS[number / 36 % 36]}${DIGITS[number % 36]}i"
    }

    private fun check(rank: String) =
        require(rank.isNotEmpty() && rank.all { it in DIGITS } && !rank.endsWith('0')) { "'$rank' is not a rank" }
}
