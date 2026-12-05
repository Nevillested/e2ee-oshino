package com.oshinobu.core

import com.oshinobu.core.season.WinterSeason
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WinterSeasonTest {
    @Test
    fun activeFromDecember20ToJanuary20Inclusive() {
        assertFalse(WinterSeason.isActive(12, 19))
        assertTrue(WinterSeason.isActive(12, 20))
        assertTrue(WinterSeason.isActive(12, 31))
        assertTrue(WinterSeason.isActive(1, 1))
        assertTrue(WinterSeason.isActive(1, 20))
        assertFalse(WinterSeason.isActive(1, 21))
        assertFalse(WinterSeason.isActive(6, 15))
        assertFalse(WinterSeason.isActive(11, 30))
        assertFalse(WinterSeason.isActive(2, 1))
    }
}
