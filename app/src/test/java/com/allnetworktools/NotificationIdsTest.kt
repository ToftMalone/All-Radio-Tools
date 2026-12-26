package com.allnetworktools

import com.allnetworktools.data.CellAnomalyKind
import com.allnetworktools.data.NotificationIds
import com.allnetworktools.data.RequestCodes
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two background tools sharing a number replace each other's notification, or open each other's page. */
class NotificationIdsTest {
    /** Every constant of [c], so that a new one is checked without being listed here. */
    private fun constants(c: Class<*>): Map<String, Int> =
        // The Compose compiler adds a field of its own, $stable.
        c.declaredFields.filter { it.type == Int::class.javaPrimitiveType && '$' !in it.name }.associate { it.isAccessible = true; it.name to it.getInt(null) }

    private fun assertUnique(all: Map<String, Int>) {
        assertTrue(all.isNotEmpty())
        val twice = all.entries.groupBy { it.value }.filter { it.value.size > 1 }.map { (v, e) -> "$v: ${e.map { it.key }}" }
        assertEquals(emptyList<String>(), twice)
    }

    @Test fun everyNotificationHasItsOwnNumber() = assertUnique(constants(NotificationIds::class.java))

    @Test fun everyRequestCodeIsItsOwn() = assertUnique(constants(RequestCodes::class.java))

    @Test fun theAlertsWithSeveralNumbersKeepClearOfTheOthers() {
        val ranges = mapOf(
            "DRONE_ALERTS" to (NotificationIds.DRONE_ALERTS..NotificationIds.DRONE_ALERTS + 0xFFFF),
            "CELL_ALERTS" to (NotificationIds.CELL_ALERTS until NotificationIds.CELL_ALERTS + CellAnomalyKind.entries.size),
        )
        val all = constants(NotificationIds::class.java)
        ranges.forEach { (name, range) ->
            assertEquals(name, emptyMap<String, Int>(), all.filter { it.key != name && it.value in range })
        }
    }

    /** A number written in place would escape the checks above. */
    @Test fun noNumberIsWrittenInPlace() {
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val inPlace = Regex("""PendingIntent\.get\w+\(\s*\w+,\s*\d|(?:\.notify|startForeground)\(\s*\d""")
        val found = src.walkTopDown().filter { it.extension == "kt" }.filter { inPlace.containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals(emptyList<String>(), found)
    }
}
