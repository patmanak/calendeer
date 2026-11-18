// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Preserve the signed original slot, even if a moved child's DTSTART has a different kind. */
internal object ProtonDetachedEventPatch {
    private val dateTime = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", java.util.Locale.ROOT)

    private fun field(text: String, name: String): ProtonEventLines.Block {
        val blocks = ProtonEventLines.blocks(text)
        val start = blocks.single { it.logical.equals("BEGIN:VEVENT", true) }
        val end = blocks.single { it.logical.equals("END:VEVENT", true) }
        val direct = blocks.filter { it.start >= start.end && it.end <= end.start }
        require(direct.none { ProtonEventLines.property(it.logical).first in setOf("BEGIN", "END") })
        return blocks.single { ProtonEventLines.property(it.logical).first == name }.also { require(it in direct) }
    }

    fun sequence(text: String): Int {
        val line = field(text, "SEQUENCE").logical
        require(line.substringBefore(':').equals("SEQUENCE", true))
        val digits = line.substringAfter(':')
        require(digits.matches(Regex("[0-9]+")))
        return requireNotNull(digits.trimStart('0').ifEmpty { "0" }.toIntOrNull())
    }

    private fun originalLine(point: RecurrencePoint, master: EventTime): String = when (point) {
        is RecurrencePoint.AllDay -> {
            require(master is EventTime.AllDay)
            "RECURRENCE-ID;VALUE=DATE:" + DateTimeFormatter.BASIC_ISO_DATE.format(point.date)
        }
        is RecurrencePoint.Timed -> {
            require(master is EventTime.Timed && point.instant.nano == 0)
            val local = point.instant.atZone(master.zone)
            require(master.zone.rules.getValidOffsets(local.toLocalDateTime()).single() == local.offset)
            if (master.zone == ZoneOffset.UTC) "RECURRENCE-ID:" + dateTime.format(local) + "Z"
            else "RECURRENCE-ID;TZID=" + master.zone.id + ":" + dateTime.format(local)
        }
    }

    fun patch(original: ProtonEventTextParts, before: EventContent, after: EventContent,
        masterTime: EventTime, masterSequence: Int, timestamp: Instant): ProtonEventTextParts {
        val recurrence = requireNotNull(before.recurrence)
        require(before.recurrence == after.recurrence && masterSequence >= 0)
        require(before.description == after.description && before.location == after.location)
        ProtonOccurrenceInviteFields.personalOnly(before, after)
        val clear = original.clearShared
        val slot = field(clear, "RECURRENCE-ID")
        require(slot.logical == originalLine(requireNotNull(recurrence.original), masterTime))
        val rawSlot = clear.substring(slot.start, slot.end)
        val stripped = ProtonEventTextParts(clear.removeRange(slot.start, slot.end), original.encryptedShared)
        val patched = ProtonSharedTextPatcher.patchPersonalAt(stripped, recurrence.uid, before.copy(recurrence = null),
            after.copy(recurrence = null), timestamp)
        val moved = (before.time is EventTime.AllDay) != (after.time is EventTime.AllDay) ||
            ProtonOccurrenceInviteFields.occurrenceBounds(before.time) != ProtonOccurrenceInviteFields.occurrenceBounds(after.time)
        val baseline = maxOf(sequence(clear), masterSequence)
        val next = if (moved) Math.addExact(baseline, 1) else baseline
        val number = field(patched.clearShared, "SEQUENCE")
        val replaced = patched.clearShared.replaceRange(number.start, number.end, "SEQUENCE:" + next + "\r\n")
        val end = ProtonEventLines.blocks(replaced).single { it.logical.equals("END:VEVENT", true) }.start
        return ProtonEventTextParts(replaced.substring(0, end) + rawSlot + replaced.substring(end), patched.encryptedShared)
    }
}
