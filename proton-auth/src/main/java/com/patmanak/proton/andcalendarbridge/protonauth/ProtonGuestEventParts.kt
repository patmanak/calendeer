// SPDX-License-Identifier: GPL-3.0-only
// Bounded form of Proton Calendar ICalUtilsImpl.splitICalendarIntoParts for a single organizer guest.
package com.patmanak.proton.andcalendarbridge.protonauth

import biweekly.Biweekly
import biweekly.ICalendar
import biweekly.component.VEvent
import biweekly.property.Attendee
import biweekly.parameter.ParticipationLevel
import biweekly.parameter.ParticipationStatus
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date

private val stampFormat = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
internal enum class GuestPartition(val fields: Set<String>) {
    CLEAR(setOf("UID", "DTSTAMP", "SEQUENCE", "DTSTART", "DTEND", "CREATED", "LAST-MODIFIED", "ORGANIZER")),
    SECRET(setOf("UID", "DTSTAMP", "SUMMARY", "DESCRIPTION", "LOCATION")),
    CALENDAR(setOf("UID", "DTSTAMP", "STATUS", "TRANSP")),
    GUEST(setOf("UID", "DTSTAMP", "ATTENDEE")),
}

/** Authenticate first, then combine only fields in their defined partition. No parser-invented defaults. */
internal class ProtonGuestEventPart(private val raw: String, uid: String, kind: GuestPartition) {
    private val blocks = ProtonEventLines.blocks(raw)
    private val end = blocks.single { it.logical == "END:VEVENT" }
    private val begin = blocks.single { it.logical == "BEGIN:VEVENT" }
    val fields: Map<String, ProtonEventLines.Block>
    val stamp: String
    init {
        require(blocks.first().logical == "BEGIN:VCALENDAR" && blocks.last().logical == "END:VCALENDAR" &&
            blocks.size in 6..64 && end == blocks[blocks.lastIndex - 1] && begin.start < end.start)
        val wrapper = blocks.drop(1).takeWhile { it !== begin }.map { it.logical }
        require(wrapper.map { it.substringBefore(':') }.distinct().size == wrapper.size &&
            wrapper.all { it == "VERSION:2.0" || it == "CALSCALE:GREGORIAN" || it.startsWith("PRODID:") && it.length <= 512 })
        val body = blocks.filter { it.start > begin.start && it.start < end.start }
        fields = body.associateBy { ProtonEventLines.property(it.logical).first }
        require(fields.size == body.size && fields.keys.all { it in kind.fields } && fields["UID"]?.logical == "UID:$uid")
        stamp = fields.getValue("DTSTAMP").logical.removePrefix("DTSTAMP:")
        require(stamp.matches(Regex("[0-9]{8}T[0-9]{6}Z")))
        if (kind == GuestPartition.CLEAR) require(fields.keys.containsAll(setOf("SEQUENCE", "DTSTART", "DTEND")))
        if (kind == GuestPartition.GUEST) require("ATTENDEE" in fields)
    }

    fun updated(timestamp: Instant, ownerWhenAbsent: String? = null): String {
        val next = stampFormat.format(timestamp)
        require(next > stamp && (fields["LAST-MODIFIED"]?.logical?.substringAfter(':') ?: "") <= next)
        val edits = listOfNotNull(fields["DTSTAMP"], fields["LAST-MODIFIED"]).sortedByDescending { it.start }
        val result = StringBuilder(raw)
        if (ownerWhenAbsent != null) {
            require("ORGANIZER" !in fields && ownerWhenAbsent.none { it.isWhitespace() || it.isISOControl() || it in "%?#\"<>,;:\\" })
            result.insert(end.start, "ORGANIZER:mailto:$ownerWhenAbsent\r\n")
        }
        for (block in edits) result.replace(block.start, block.end, block.logical.substringBefore(':') + ":" + next + "\r\n")
        return result.toString()
    }

    override fun toString() = "ProtonGuestEventPart(redacted)"
}

internal fun guestMergedCalendar(parts: List<ProtonGuestEventPart>, organizerWhenAbsent: String? = null): String {
    val principal = parts.first()
    require(parts.all { it.stamp == principal.stamp })
    val fields = parts.flatMapIndexed { index, part ->
        part.fields.filterKeys { index == 0 || it !in setOf("UID", "DTSTAMP") }.values.map { it.logical }
    }.toMutableList()
    if (organizerWhenAbsent != null) {
        require("ORGANIZER" !in principal.fields && organizerWhenAbsent.none { it.isWhitespace() || it.isISOControl() || it in "%?#\"<>,;:\\" })
        fields.add("ORGANIZER:mailto:$organizerWhenAbsent")
    }
    val merged = (listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Calendeer//Calendar Bridge//EN", "BEGIN:VEVENT") +
        fields + listOf("END:VEVENT", "END:VCALENDAR", "")).joinToString("\r\n")
    return requireNotNull(guestCalendarWithoutAlarms(merged))
}

internal fun guestAttendeeFragment(uid: String, timestamp: Instant, email: String, token: String): String {
    val attendee = Attendee(null, email).apply {
        rsvp = true
        participationLevel = ParticipationLevel.REQUIRED
        participationStatus = ParticipationStatus.NEEDS_ACTION
        addParameter("X-PM-TOKEN", token)
    }
    val event = VEvent().apply { setUid(uid); setDateTimeStamp(Date.from(timestamp)); addAttendee(attendee) }
    return Biweekly.write(ICalendar().apply { setProductId("-//Calendeer//Calendar Bridge//EN"); addEvent(event) }).go()
}
