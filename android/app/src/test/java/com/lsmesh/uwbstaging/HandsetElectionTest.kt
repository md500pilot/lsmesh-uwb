package com.lsmesh.uwbstaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HandsetElectionTest {
    @Test fun conflictingClaimsConvergeAndLostKeeperExpires() {
        val election = HandsetElection(26)
        assertNull(election.update(0, 90))
        assertEquals(26, election.update(3000, 90))
        election.observe(6, 100, 6, 4000)
        assertEquals(26, election.update(4000, 90))
        election.observe(6, 100, 6, 7000)
        assertEquals(6, election.update(7000, 90))
        assertEquals(26, election.update(13001, 90))
    }
}
