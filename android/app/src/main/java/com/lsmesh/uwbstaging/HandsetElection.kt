package com.lsmesh.uwbstaging

/** Bench election within one authenticated Wi-Fi Aware group. Times are local monotonic milliseconds. */
internal class HandsetElection(private val self: Int) {
    private data class Candidate(val battery: Int, val claimedKeeper: Int, val heardMs: Long)
    private val candidates = mutableMapOf<Int, Candidate>()
    private var keeper: Int? = null
    private var challenger: Int? = null
    private var challengeSince = 0L
    private var startedAt: Long? = null

    fun observe(node: Int, battery: Int, claimedKeeper: Int, now: Long) {
        if (node in listOf(6, 21, 22, 26) && battery in 0..100)
            candidates[node] = Candidate(battery, claimedKeeper, now)
    }

    fun update(now: Long, battery: Int): Int? {
        observe(self, battery, keeper ?: 0, now)
        candidates.entries.removeIf { now - it.value.heardMs > 6000 }
        val eligible = candidates.filterValues { it.battery >= 40 }
        val best = eligible.entries.sortedWith(compareByDescending<Map.Entry<Int, Candidate>> {
            it.value.battery
        }.thenBy { it.key }).firstOrNull()?.key
        val start = startedAt ?: now.also { startedAt = it }
        if (now - start < 3000) return null
        val current = keeper
        val conflictingClaims = eligible.values.any { it.claimedKeeper != current && it.claimedKeeper in eligible }
        if (current == null || current !in eligible) {
            keeper = best
            challenger = null
        } else if (best != null && best != current &&
            (conflictingClaims || eligible.getValue(best).battery > eligible.getValue(current).battery + 25)) {
            if (challenger != best) {
                challenger = best
                challengeSince = now
            } else if (now - challengeSince >= 3000) {
                keeper = best
                challenger = null
            }
        } else {
            challenger = null
        }
        return keeper
    }
}
