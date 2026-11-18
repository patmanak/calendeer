// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class ProtonDetachedEventPatchTest {
    private val day = LocalDate.parse("2030-04-02")
    private val time = EventTime.AllDay(day, day.plusDays(1))
    private val child = EventContent("Old", time, details = EventDetails(),
        recurrence = EventRecurrence("uid", original = RecurrencePoint.AllDay(day)))
    private fun part(body: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:uid\r\nDTSTAMP:20300401T120000Z\r\n" +
        body + "END:VEVENT\r\nEND:VCALENDAR\r\n"
    private val slot = "RECURRENCE-ID;VALUE=DATE:20300402\r\n"
    private val source = ProtonEventTextParts(part("SEQUENCE:2\r\nDTSTART;VALUE=DATE:20300402\r\nDTEND;VALUE=DATE:20300403\r\n" +
        slot + "X-FIXTURE:preserve\r\n"), part("SUMMARY:Old\r\n"))
    private fun patch(after: EventContent, value: ProtonEventTextParts = source) =
        ProtonDetachedEventPatch.patch(value, child, after, time, 9, Instant.parse("2030-04-02T12:00:00Z"))

    @Test fun titleKeepsOriginalSlotAndRaisesSequenceToTheParents() {
        val changed = patch(child.copy(title = "Edited"))
        assertTrue(changed.clearShared.contains(slot))
        assertTrue(changed.clearShared.contains("SEQUENCE:9\r\n"))
        assertTrue(changed.clearShared.contains("X-FIXTURE:preserve\r\n"))
        assertTrue(changed.encryptedShared.contains("SUMMARY:Edited\r\n"))
    }
    @Test fun movingIncrementsTheGreaterSequenceExactlyOnce() {
        val changed = patch(child.copy(time = EventTime.AllDay(day.plusDays(2), day.plusDays(3))))
        assertTrue(changed.clearShared.contains("SEQUENCE:10\r\n"))
        assertTrue(changed.clearShared.contains(slot))
    }
    @Test fun rejectsForeignOrDuplicateSignedSlot() {
        for (wrong in listOf(slot + slot, slot.replace("0402", "0404")))
            assertThrows(IllegalArgumentException::class.java) {
                patch(child.copy(title = "Edited"), ProtonEventTextParts(source.clearShared.replace(slot, wrong), source.encryptedShared))
            }
    }
}
