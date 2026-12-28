package com.example.pokerhelper

data class Card(val rank: Int, val suit: Char) // rank: 2..14 (11=J, 12=Q, 13=K, 14=A), suit: H, D, S, C

object PokerEngine {

    /**
     * Optimal Jacks or Better strategy tailored for Stake's paytable:
     * Royal Flush 800x | Straight Flush 60x | 4 of a Kind 22x | Full House 9x
     * Flush 6x | Straight 4x | 3 of a Kind 3x | 2 Pair 2x | Jacks or Better 1x
     *
     * Returns sorted list of 0-based indices (0..4) to HOLD.
     */
    fun getOptimalHolds(cards: List<Card>): List<Int> {
        if (cards.size != 5) return emptyList()

        val byRank = cards.indices.groupBy { cards[it].rank }
        val bySuit = cards.indices.groupBy { cards[it].suit }

        val maxSuitGroup = bySuit.values.maxByOrNull { it.size } ?: emptyList()
        val isFlush = maxSuitGroup.size == 5
        val isStraight = isStraightRanks(cards.map { it.rank })

        // 1. Royal Flush, Straight Flush, Four of a Kind
        if (isFlush && isStraight) return listOf(0, 1, 2, 3, 4)
        val quads = byRank.values.firstOrNull { it.size == 4 }
        if (quads != null) return quads.sorted()

        // 2. 4 to a Royal Flush
        findBestSubset(cards, bySuit, 4) { isRoyalSubset(it) }?.let { return it }

        // 3. Full House, Flush, Straight, Three of a Kind
        val trips = byRank.values.firstOrNull { it.size == 3 }
        val pairs = byRank.values.filter { it.size == 2 }
        if (trips != null && pairs.isNotEmpty()) return listOf(0, 1, 2, 3, 4)
        if (isFlush) return listOf(0, 1, 2, 3, 4)
        if (isStraight) return listOf(0, 1, 2, 3, 4)
        if (trips != null) return trips.sorted()

        // 4. 4 to a Straight Flush
        findBestSubset(cards, bySuit, 4) { isStraightDrawSubset(it, 4) }?.let { return it }

        // 5. Two Pair
        if (pairs.size == 2) return (pairs[0] + pairs[1]).sorted()

        // 6. High Pair (J, Q, K, A)
        val highPair = pairs.firstOrNull { cards[it[0]].rank >= 11 }
        if (highPair != null) return highPair.sorted()

        // 7. 3 to a Royal Flush
        findBestSubset(cards, bySuit, 3) { isRoyalSubset(it) }?.let { return it }

        // 8. 4 to a Flush
        if (maxSuitGroup.size == 4) return maxSuitGroup.sorted()

        // 9. Low Pair (2..10)
        val lowPair = pairs.firstOrNull()
        if (lowPair != null) return lowPair.sorted()

        // 10. 4 to an Outside Straight (e.g. 5-6-7-8, not A-2-3-4 or J-Q-K-A)
        findOutsideStraight4(cards)?.let { return it }

        // 11. 2 Suited High Cards (J, Q, K, A of same suit)
        val suitedHigh2 = bySuit.values
            .map { idxs -> idxs.filter { cards[it].rank >= 11 } }
            .firstOrNull { it.size >= 2 }
        if (suitedHigh2 != null) return suitedHigh2.sortedByDescending { cards[it].rank }.take(2).sorted()

        // 12. 3 to a Straight Flush
        findBestSubset(cards, bySuit, 3) { isStraightDrawSubset(it, 3) }?.let { return it }

        // 13. 2 Unsuited High Cards (lowest 2 if more than 2, e.g. Q+J over K+J)
        val highCards = cards.indices.filter { cards[it].rank >= 11 }.sortedBy { cards[it].rank }
        if (highCards.size >= 2) return highCards.take(2).sorted()

        // 14. Suited 10 + High Card (10J, 10Q, 10K)
        for (idxs in bySuit.values) {
            val ten = idxs.firstOrNull { cards[it].rank == 10 }
            val high = idxs.firstOrNull { cards[it].rank in 11..13 }
            if (ten != null && high != null) return listOf(ten, high).sorted()
        }

        // 15. Single High Card (J, Q, K, A)
        if (highCards.isNotEmpty()) return listOf(highCards.last())

        // 16. Draw 5 new cards
        return emptyList()
    }

    private fun isStraightRanks(ranks: List<Int>): Boolean {
        val sorted = ranks.distinct().sorted()
        if (sorted.size != 5) return false
        if (sorted[4] - sorted[0] == 4) return true
        // Wheel straight: A-2-3-4-5
        return sorted == listOf(2, 3, 4, 5, 14)
    }

    private fun isRoyalSubset(ranks: List<Int>): Boolean {
        return ranks.all { it >= 10 } && ranks.distinct().size == ranks.size
    }

    private fun isStraightDrawSubset(ranks: List<Int>, size: Int): Boolean {
        val distinct = ranks.distinct().sorted()
        if (distinct.size != size) return false
        if (distinct.last() - distinct.first() <= 4) return true
        // Handle Ace-low straight draws (A-2-3-4-5)
        if (distinct.contains(14)) {
            val low = distinct.map { if (it == 14) 1 else it }.sorted()
            if (low.last() - low.first() <= 4) return true
        }
        return false
    }

    private fun findBestSubset(
        cards: List<Card>,
        bySuit: Map<Char, List<Int>>,
        size: Int,
        predicate: (List<Int>) -> Boolean
    ): List<Int>? {
        for (suitGroup in bySuit.values) {
            if (suitGroup.size < size) continue
            val combos = combinations(suitGroup, size)
            for (combo in combos) {
                if (predicate(combo.map { cards[it].rank })) {
                    return combo.sorted()
                }
            }
        }
        return null
    }

    private fun findOutsideStraight4(cards: List<Card>): List<Int>? {
        val combos = combinations(listOf(0, 1, 2, 3, 4), 4)
        for (combo in combos) {
            val ranks = combo.map { cards[it].rank }.distinct().sorted()
            if (ranks.size == 4 && ranks[3] - ranks[0] == 3 && ranks[0] >= 2 && ranks[3] <= 13) {
                return combo.sorted()
            }
        }
        return null
    }

    private fun combinations(list: List<Int>, k: Int): List<List<Int>> {
        if (k == 0) return listOf(emptyList())
        if (list.isEmpty()) return emptyList()
        val head = list.first()
        val tail = list.drop(1)
        val withHead = combinations(tail, k - 1).map { listOf(head) + it }
        val withoutHead = combinations(tail, k)
        return withHead + withoutHead
    }
}
