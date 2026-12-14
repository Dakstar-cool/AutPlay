package app.autplay.application.recommendation

import org.junit.Assert.*
import org.junit.Test

class WaveActivitiesTest {
    @Test fun lookupIncludesUnavailableActivitiesWithoutConfusingSearchAliasesWithMetadata() {
        val all = WaveActivities.search("")
        assertEquals(10, all.size)
        assertEquals(all.toSet().size, all.size)
        all.forEach { assertEquals(it, WaveActivities.fromTag(it)) }
        for (query in listOf("спать", "Сон", "заснуть", "перед сном")) {
            assertEquals(listOf("sleep"), WaveActivities.search(query))
        }
        for (query in listOf("бег", "бегать", "пробежка", "для бега")) {
            assertEquals(listOf("running"), WaveActivities.search(query))
        }
        assertEquals(listOf("workout", "running"), WaveActivities.search(" ТРЕНИРОВКА "))
        assertEquals("workout", WaveActivities.fromTag("workout"))
        assertEquals("running", WaveActivities.fromTag("running"))
        assertNull(WaveActivities.fromTag("пробежка"))
        assertTrue(WaveActivities.search("no such mix").isEmpty())
    }
}
