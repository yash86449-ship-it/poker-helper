package com.example.pokerhelper

data class Card(val rank: Int, val suit: Char) {
    companion object {
        fun parse(raw: String): Card? {
            val s = raw.trim().uppercase()
            if (s.length < 2) return null
            val suit = s.last()
            if (suit !in listOf('S', 'H', 'D', 'C')) return null
            val rankStr = s.dropLast(1)
            val rank = when (rankStr) {
                "2" -> 2; "3" -> 3; "4" -> 4; "5" -> 5; "6" -> 6
                "7" -> 7; "8" -> 8; "9" -> 9; "10", "T" -> 10
                "J" -> 11; "Q" -> 12; "K" -> 13; "A" -> 14
                else -> return null
            }
            return Card(rank, suit)
        }
    }
}

object PokerEngine {
    /**
     * Returns indices (0..4) of cards to HOLD using simplified Jacks or Better strategy.
     */
    fun getOptimalHolds(cards: List<Card>): List<Int> {
        if (cards.size != 5) return emptyList()

        val rankCounts = cards.groupingBy { it.rank }.eachCount()
        val suitCounts = cards.groupingBy { it.suit }.eachCount()

        val isFlush = suitCounts.values.any { it == 5 }
        val sortedRanks = cards.map { it.rank }.sorted()
        val isStraight = sortedRanks.zipWithNext().all { (a, b) -> b - a == 1 } ||
                sortedRanks == listOf(2, 3, 4, 5, 14)

        // 1. Hold made Straight / Flush / Full House / Four of a Kind
        if (isFlush || isStraight) return listOf(0, 1, 2, 3, 4)
        if (rankCounts.values.any { it == 4 }) {
            val quadRank = rankCounts.entries.first { it.value == 4 }.key
            return cards.indices.filter { cards[it].rank == quadRank }
        }
        if (rankCounts.values.contains(3) && rankCounts.values.contains(2)) {
            return listOf(0, 1, 2, 3, 4)
        }

        // 2. Hold 4 to a Flush
        suitCounts.entries.firstOrNull { it.value == 4 }?.let { entry ->
            return cards.indices.filter { cards[it].suit == entry.key }
        }

        // 3. Hold Three of a Kind
        rankCounts.entries.firstOrNull { it.value == 3 }?.let { entry ->
            return cards.indices.filter { cards[it].rank == entry.key }
        }

        // 4. Hold Two Pair
        val pairs = rankCounts.filter { it.value == 2 }.keys
        if (pairs.size == 2) {
            return cards.indices.filter { cards[it].rank in pairs }
        }

        // 5. Hold High Pair (J, Q, K, A)
        pairs.firstOrNull { it >= 11 }?.let { highPair ->
            return cards.indices.filter { cards[it].rank == highPair }
        }

        // 6. Hold 3 to a Flush
        suitCounts.entries.firstOrNull { it.value == 3 }?.let { entry ->
            return cards.indices.filter { cards[it].suit == entry.key }
        }

        // 7. Hold Low Pair (2..10)
        pairs.firstOrNull()?.let { lowPair ->
            return cards.indices.filter { cards[it].rank == lowPair }
        }

        // 8. Hold High Cards (J, Q, K, A)
        val highCards = cards.indices.filter { cards[it].rank >= 11 }
        if (highCards.isNotEmpty()) return highCards

        return emptyList()
    }
}
