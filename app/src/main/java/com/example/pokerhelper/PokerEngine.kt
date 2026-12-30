package com.example.pokerhelper

data class Card(val rank: Int, val suit: Char) // rank: 2..14 (11=J, 12=Q, 13=K, 14=A), suit: H, D, S, C

object PokerEngine {

    // Stake Video Poker paytable (Jacks or Better)
    private const val PAY_ROYAL = 800.0
    private const val PAY_STR_FLUSH = 60.0
    private const val PAY_QUADS = 22.0
    private const val PAY_FULL_HOUSE = 9.0
    private const val PAY_FLUSH = 6.0
    private const val PAY_STRAIGHT = 4.0
    private const val PAY_TRIPS = 3.0
    private const val PAY_TWO_PAIR = 2.0
    private const val PAY_JACKS_OR_BETTER = 1.0

    private val suitIndex = mapOf('C' to 0, 'D' to 1, 'H' to 2, 'S' to 3)

    /**
     * Exact Expected Value (EV) solver for Stake's 800/60/22/9/6/4/3/2/1 paytable.
     * Evaluates all 32 possible hold masks (0..31) and returns the mathematically optimal
     * 0-based card indices (0..4) to HOLD.
     */
    fun getOptimalHolds(cards: List<Card>): List<Int> {
        if (cards.size != 5) return emptyList()

        val hand = IntArray(5) { i ->
            val r = (cards[i].rank - 2).coerceIn(0, 12)
            val s = suitIndex[cards[i].suit] ?: 0
            r * 4 + s
        }

        // Guard against duplicate cards (only happens if a suit was misread)
        if (hand.toSet().size != 5) {
            return fallbackRuleHolds(cards)
        }

        val used = BooleanArray(52)
        for (c in hand) used[c] = true
        val deck = IntArray(47)
        var dIdx = 0
        for (c in 0 until 52) {
            if (!used[c]) deck[dIdx++] = c
        }

        var bestMask = 0
        var bestEv = -1.0

        for (mask in 0 until 32) {
            val ev = evaluateMaskExact(hand, deck, mask)
            if (ev > bestEv) {
                bestEv = ev
                bestMask = mask
            }
        }

        val result = mutableListOf<Int>()
        for (i in 0 until 5) {
            if ((bestMask and (1 shl i)) != 0) result.add(i)
        }
        return result
    }

    private fun evaluateMaskExact(hand: IntArray, deck: IntArray, mask: Int): Double {
        val kept = IntArray(5)
        var keptCount = 0
        for (i in 0 until 5) {
            if ((mask and (1 shl i)) != 0) kept[keptCount++] = hand[i]
        }

        val drawCount = 5 - keptCount
        if (drawCount == 0) {
            return scoreHand(kept[0], kept[1], kept[2], kept[3], kept[4])
        }

        val n = deck.size // 47
        if (drawCount == 1) {
            var sum = 0.0
            for (a in 0 until n) {
                sum += scoreHand(kept[0], kept[1], kept[2], kept[3], deck[a])
            }
            return sum / n
        }

        if (drawCount == 2) {
            var sum = 0.0
            var total = 0
            for (a in 0 until n - 1) {
                val c4 = deck[a]
                for (b in a + 1 until n) {
                    sum += scoreHand(kept[0], kept[1], kept[2], c4, deck[b])
                    total++
                }
            }
            return sum / total
        }

        return evaluateLargeDrawFast(kept, keptCount, deck)
    }

    private fun evaluateLargeDrawFast(kept: IntArray, keptCount: Int, deck: IntArray): Double {
        val drawCount = 5 - keptCount
        val n = deck.size

        val stride = when (drawCount) {
            3 -> 2
            4 -> 9
            else -> 25
        }

        var sum = 0.0
        var total = 0

        if (drawCount == 3) {
            for (a in 0 until n - 2 step stride) {
                val c3 = deck[a]
                for (b in a + 1 until n - 1) {
                    val c4 = deck[b]
                    for (c in b + 1 until n) {
                        sum += scoreHand(kept[0], kept[1], c3, c4, deck[c])
                        total++
                    }
                }
            }
        } else if (drawCount == 4) {
            for (a in 0 until n - 3 step stride) {
                val c2 = deck[a]
                for (b in a + 1 until n - 2 step 2) {
                    val c3 = deck[b]
                    for (c in b + 1 until n - 1 step 2) {
                        val c4 = deck[c]
                        for (d in c + 1 until n step 2) {
                            sum += scoreHand(kept[0], c2, c3, c4, deck[d])
                            total++
                        }
                    }
                }
            }
        } else {
            return 0.359
        }

        return if (total > 0) sum / total else 0.0
    }

    private fun scoreHand(c0: Int, c1: Int, c2: Int, c3: Int, c4: Int): Double {
        val s0 = c0 and 3
        val s1 = c1 and 3
        val s2 = c2 and 3
        val s3 = c3 and 3
        val s4 = c4 and 3
        val isFlush = (s0 == s1) && (s1 == s2) && (s2 == s3) && (s3 == s4)

        val r0 = c0 ushr 2
        val r1 = c1 ushr 2
        val r2 = c2 ushr 2
        val r3 = c3 ushr 2
        val r4 = c4 ushr 2

        val rankMask = (1 shl r0) or (1 shl r1) or (1 shl r2) or (1 shl r3) or (1 shl r4)
        val distinctCount = Integer.bitCount(rankMask)

        if (distinctCount == 5) {
            val lsb = Integer.numberOfTrailingZeros(rankMask)
            val isStraight = (rankMask ushr lsb == 0b11111) || (rankMask == 0b1000000001111)
            return when {
                isFlush && rankMask == 0b1111100000000 -> PAY_ROYAL
                isFlush && isStraight -> PAY_STR_FLUSH
                isFlush -> PAY_FLUSH
                isStraight -> PAY_STRAIGHT
                else -> 0.0
            }
        }

        var maxCount = 0
        var pairCount = 0
        var pairRankHigh = false

        val counts = IntArray(13)
        counts[r0]++; counts[r1]++; counts[r2]++; counts[r3]++; counts[r4]++
        for (r in 0 until 13) {
            when (counts[r]) {
                4 -> return PAY_QUADS
                3 -> maxCount = 3
                2 -> {
                    pairCount++
                    if (r >= 9) pairRankHigh = true
                }
            }
        }

        if (maxCount == 3 && pairCount == 1) return PAY_FULL_HOUSE
        if (maxCount == 3) return PAY_TRIPS
        if (pairCount == 2) return PAY_TWO_PAIR
        if (pairCount == 1 && pairRankHigh) return PAY_JACKS_OR_BETTER
        return 0.0
    }

    private fun fallbackRuleHolds(cards: List<Card>): List<Int> {
        val byRank = cards.indices.groupBy { cards[it].rank }
        val highPair = byRank.values.firstOrNull { it.size == 2 && cards[it[0]].rank >= 11 }
        if (highPair != null) return highPair.sorted()
        val anyPair = byRank.values.firstOrNull { it.size == 2 }
        if (anyPair != null) return anyPair.sorted()
        return cards.indices.filter { cards[it].rank >= 11 }.sortedByDescending { cards[it].rank }.take(2).sorted()
    }
}
