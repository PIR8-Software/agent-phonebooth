package com.agentphonebooth.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactNameMatcherTest {
    @Test
    fun firstNameOrFullNameMatches() {
        assertTrue(ContactNameMatcher.matches("Casey Example", "Casey"))
        assertTrue(ContactNameMatcher.matches("Casey", "casey"))
        assertTrue(ContactNameMatcher.matches("Example, Casey", "Casey"))
        assertFalse(ContactNameMatcher.matches("Ann Casey", "Casey"))
        assertFalse(ContactNameMatcher.matches("Bryce", "Casey"))
        assertFalse(ContactNameMatcher.matches("Robin", "Casey"))
        assertFalse(ContactNameMatcher.matches("Casein", "Casey"))
        assertFalse(ContactNameMatcher.matches("CaseyAnn", "Casey"))
    }

    @Test
    fun uniqueNumberTreatsSamePersonFormatsAsOne() {
        assertEquals(
            "2025550100",
            ContactNameMatcher.uniqueNumber(listOf("+1 (202) 555-0100", "202-555-0100")),
        )
        assertEquals(
            "2025550100",
            ContactNameMatcher.uniqueNumber(
                listOf("2025550100", "2025550199"),
                preferred = listOf("202-555-0100"),
            ),
        )
        assertNull(ContactNameMatcher.uniqueNumber(listOf("2025550100", "2025550199")))
        assertNull(ContactNameMatcher.uniqueNumber(listOf("not-a-number")))
    }

    @Test
    fun pickSingleContactNumberUsesFirstMobileWhenSeveral() {
        assertEquals(
            "2025550100",
            ContactNameMatcher.pickSingleContactNumber(
                numbers = listOf("2025550100", "2025550199", "2025550188"),
                mobile = listOf("2025550100", "2025550199", "2025550188"),
            ),
        )
        assertEquals(
            "2025550100",
            ContactNameMatcher.pickSingleContactNumber(
                numbers = listOf("2025550199", "2025550100"),
                primary = listOf("202-555-0100"),
            ),
        )
    }
}
