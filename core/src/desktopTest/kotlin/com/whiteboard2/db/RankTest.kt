package com.whiteboard2.db

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RankTest {
    @Test
    fun fitsBetweenAnyTwo() {
        assertEquals("i", Rank.between(null, null))
        assertEquals("j", Rank.between("i", null))
        assertEquals("ii", Rank.between("i", "j"))
        assertEquals("i9", Rank.between("i", "ii"))
        assertEquals("0i", Rank.between(null, "1"))
        val ranks = (listOf("1", "z", "zz", "01", "0001", "i", "i01", "i1", "ii", "iz", "izz") + (0..40).map(Rank::ofPosition)).sorted()
        for (low in listOf(null) + ranks) for (high in ranks + null) {
            if (low != null && high != null && low >= high) continue
            val rank = Rank.between(low, high)
            assertTrue((low == null || low < rank) && (high == null || rank < high) && !rank.endsWith('0'), "$low < $rank < $high")
        }
    }

    @Test
    fun staysSortedAndShortAfterManyInserts() {
        val random = Random(1)
        val ranks = ArrayList<String>()
        repeat(20_000) {
            val place = random.nextInt(ranks.size + 1)
            ranks.add(place, Rank.between(ranks.getOrNull(place - 1), ranks.getOrNull(place)))
        }
        assertEquals(ranks.sorted(), ranks)
        assertEquals(ranks.size, ranks.toSet().size)
        assertTrue(ranks.maxOf { it.length } <= 12, "longest: ${ranks.maxOf { it.length }}")
        var last: String? = null
        repeat(2_000) { last = Rank.between(last, null) }
        assertTrue(last!!.length <= 60)
    }

    @Test
    fun keepsTheOrderOfVersionTwo() {
        val ranks = (0..2_000).map(Rank::ofPosition)
        assertEquals(ranks.sorted(), ranks)
        assertEquals(ranks.size, ranks.toSet().size)
    }

    @Test
    fun refusesWhatIsntARank() {
        for ((low, high) in listOf("j" to "i", "i" to "i", "a0" to null, "A" to null, "" to null)) {
            assertFailsWith<IllegalArgumentException> { Rank.between(low, high) }
        }
    }
}
