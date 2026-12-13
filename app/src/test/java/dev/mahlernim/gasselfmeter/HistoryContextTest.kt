package dev.mahlernim.gasselfmeter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HistoryContextTest {
    private val profile = Profile(contract = "first")
    private val dialog = HistoryContext(profile)
    private val row = UsagePeriod("2026-01-01", "2026-01-31", 10.0)
    private val other = UsagePeriod("2026-02-01", "2026-02-28", 8.0)
    private val reading = Observation(1L, 12.0, "manual")
    private val data = AppData(profile = profile, periods = listOf(row), observations = listOf(reading))

    @Test fun reorderingAndSyncKeepUnrelatedChanges() {
        val latest = data.copy(periods = listOf(other, row), profile = profile.copy(syncTime = 123L))
        assertEquals(latest.copy(periods = listOf(other)), dialog.removePeriod(latest, row))
        assertEquals(latest.copy(observations = emptyList()), dialog.removeObservation(latest, reading))
    }

    @Test fun changedMissingAndAmbiguousRowsAreRejected() {
        for (rows in listOf(emptyList(), listOf(row.copy(usage = 9.0)), listOf(row, row))) {
            assertThrows(IllegalStateException::class.java) { dialog.removePeriod(data.copy(periods = rows), row) }
        }
        for (rows in listOf(emptyList(), listOf(reading.copy(reading = 9.0)), listOf(reading, reading))) {
            assertThrows(IllegalStateException::class.java) { dialog.removeObservation(data.copy(observations = rows), reading) }
        }
    }

    @Test fun identicalRecordsInAnotherContextAreProtected() {
        for (changed in listOf(profile.copy(contract = "second"), profile.copy(providerId = "other"), profile.copy(meter = "new"))) {
            val latest = data.copy(profile = changed)
            assertThrows(IllegalStateException::class.java) { dialog.removePeriod(latest, row) }
            assertThrows(IllegalStateException::class.java) { dialog.removeObservation(latest, reading) }
        }
    }
}
