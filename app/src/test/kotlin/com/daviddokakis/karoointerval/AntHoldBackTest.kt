package com.daviddokakis.karoointerval

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the ANT+ trainer link sends now and what waits: [holdBack]. */
class AntHoldBackTest {
    private val now = 100_000L
    private val quiet = now + 2_000L // the quiet seconds before a step
    private val loud = 0L
    private val justSent = now - 5_000L
    private val longAgo = now - ANT_RESEND_MS - 1

    @Test fun `nothing confirmed yet goes out, even in the quiet seconds`() {
        assertFalse(holdBack(342, null, now, quiet, justSent))
    }

    @Test fun `a Match PM correction waits in the quiet seconds`() {
        // 8 Dec, before step 27: 342 W held, 339 W asked 1 s before the recovery's 138 W
        assertTrue(holdBack(339, 342, now, quiet, justSent))
        assertTrue(holdBack(156, 153, now, quiet, justSent)) // before step 33
        assertTrue(holdBack(360, 348, now, quiet, justSent)) // 12 W is under 10 % of 348
    }

    @Test fun `a step's own change goes out in the quiet seconds`() {
        assertFalse(holdBack(138, 342, now, quiet, justSent))
        assertFalse(holdBack(342, 158, now, quiet, justSent))
        assertFalse(holdBack(110, 100, now, quiet, justSent)) // 10 W at 100 W
    }

    @Test fun `the same target waits in the quiet seconds, however long ago it went`() {
        assertTrue(holdBack(342, 342, now, quiet, longAgo))
    }

    @Test fun `outside them a 3 W correction goes out`() {
        assertFalse(holdBack(339, 342, now, loud, justSent))
    }

    @Test fun `outside them the same target or a watt or two waits for the repeat`() {
        assertTrue(holdBack(342, 342, now, loud, justSent))
        assertTrue(holdBack(344, 342, now, loud, justSent))
        assertFalse(holdBack(342, 342, now, loud, longAgo))
        assertFalse(holdBack(344, 342, now, loud, longAgo))
    }
}
