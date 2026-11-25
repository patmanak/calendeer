// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import biweekly.Biweekly
import com.patmanak.proton.andcalendarbridge.sync.EventContent
import com.patmanak.proton.andcalendarbridge.sync.EventTime
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonObject
import me.proton.core.user.domain.entity.UserAddress

internal class ProtonGuestReadPart(val field: String, val type: Long, val wire: JsonObject, val text: String)

/** Only called on a row that passed the importer's signature verification. */
internal fun guestOrganizerEditorEligible(row: JsonObject, content: EventContent, parts: List<ProtonGuestReadPart>,
    owner: UserAddress?): Boolean = try {
    val time = content.time as? EventTime.Timed
    val details = content.details
    require(owner != null && time?.zone?.normalized() == ZoneOffset.UTC && content.recurrence == null && details != null)
    require(row.optionalString("AddressID")?.let { it == owner.addressId.id } != false)
    require(ProtonPersonalEventUpdate.metadata(requireNotNull(time)).all { (name, value) -> row[name] == value })
    ProtonGuestCalendarWire.qualify(row)
    val uid = row.string("UID")
    fun open(field: String, type: Long, kind: GuestPartition): ProtonGuestEventPart? =
        parts.filter { it.field == field && it.type == type }.let { matches ->
            require(matches.size <= 1)
            matches.singleOrNull()?.let {
                require(it.wire.string("Author").equals(owner.email, ignoreCase = true))
                ProtonGuestEventPart(it.text, uid, kind)
            }
        }
    val clear = requireNotNull(open("SharedEvents", 2L, GuestPartition.CLEAR))
    val secret = requireNotNull(open("SharedEvents", 3L, GuestPartition.SECRET))
    val calendar = open("CalendarEvents", 2L, GuestPartition.CALENDAR)
    val guest = open("AttendeesEvents", 3L, GuestPartition.GUEST)
    val opened = listOfNotNull(clear, secret, calendar, guest)
    require(parts.size == opened.size)
    val organizer = details.organizer
    require(if (organizer == null) "ORGANIZER" !in clear.fields && guest == null else organizer.email == owner.email)
    val parsed = Biweekly.parse(guestMergedCalendar(opened, owner.email.takeIf { organizer == null })).first().events.single()
    val token = parsed.attendees.singleOrNull()?.getParameter("X-PM-TOKEN")
    require(parsed.attendees.size == if (guest == null) 0 else 1)
    require(guest == null || token != null)
    ProtonGuestCalendarWire.statusMatches(row, token)
} catch (_: Exception) { false }
