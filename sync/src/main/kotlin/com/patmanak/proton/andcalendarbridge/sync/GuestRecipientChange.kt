package com.patmanak.proton.andcalendarbridge.sync

sealed interface GuestRecipientChange {
    data class Request(val guest: EventAttendee) : GuestRecipientChange
    data class Cancel(val guest: EventAttendee) : GuestRecipientChange
}

/** The Android bridge sends only the single pending required recipient supported by the signed transport. */
fun guestOnlyChange(base: RemoteChange.Upsert, edited: EventContent): GuestRecipientChange? {
    val before = base.content
    val time = before.time as? EventTime.Timed ?: return null
    val original = before.details ?: return null
    val draft = edited.details ?: return null
    if (!base.guestOrganizerEditorEligible || time.zone.normalized() != java.time.ZoneOffset.UTC ||
        before.recurrence != null || before.copy(details = draft) != edited ||
        original.copy(attendees = draft.attendees) != draft) return null
    val adding = original.attendees.isEmpty()
    val guest = if (adding) draft.attendees.singleOrNull()
        else original.attendees.singleOrNull()?.takeIf { draft.attendees.isEmpty() }
    if (guest == null || guest.role != AttendanceRole.REQUIRED || guest.status != AttendanceStatus.NEEDS_ACTION ||
        guest.person.name.isNotEmpty() || !supportedGuestMailbox(guest.person.email) ||
        guest.person.email.equals(original.organizer?.email, ignoreCase = true)) return null
    return if (adding) GuestRecipientChange.Request(guest) else GuestRecipientChange.Cancel(guest)
}

/** The signed readback can add the authenticated organizer to a previously participant-free event. */
fun guestReadbackMatches(base: RemoteChange.Upsert, expected: EventContent, verified: RemoteChange.Upsert): Boolean {
    val change = guestOnlyChange(base, expected) ?: return false
    if (!verified.guestOrganizerEditorEligible || verified.eventId != base.eventId || verified.revision == base.revision)
        return false
    val details = requireNotNull(expected.details)
    val actualOrganizer = verified.content.details?.organizer ?: return false
    val organizer = details.organizer ?: actualOrganizer.takeIf { change is GuestRecipientChange.Request } ?: return false
    return verified.content == expected.copy(details = details.copy(organizer = organizer))
}

/**
 * Resolves one organizer-side recipient from complete, same-event snapshots.
 * Authentication of the base, account ownership, and authority to send are caller responsibilities.
 * A null result means there is no supported guest-only change.
 */
fun guestRecipientChange(
    authenticatedOrganizer: EventPerson,
    base: EventDetails,
    edited: EventDetails,
): GuestRecipientChange? {
    if (base.organizer != authenticatedOrganizer || edited.organizer != authenticatedOrganizer ||
        base.reminders != edited.reminders || !supportedGuestMailbox(authenticatedOrganizer.email)) return null

    val before = base.attendees.uniqueRecipients() ?: return null
    val after = edited.attendees.uniqueRecipients() ?: return null
    val addresses = before.keys + after.keys
    if (addresses.any { it.equals(authenticatedOrganizer.email, ignoreCase = true) || !supportedGuestMailbox(it) })
        return null
    if ((before.keys intersect after.keys).any { before[it] != after[it] }) return null

    val address = addresses.singleOrNull { it !in before || it !in after } ?: return null
    val added = after[address]
    val guest = added ?: before.getValue(address)
    if (guest.role !in setOf(AttendanceRole.REQUIRED, AttendanceRole.OPTIONAL)) return null
    if (added == null) return GuestRecipientChange.Cancel(guest)
    return if (guest.status == AttendanceStatus.NEEDS_ACTION) GuestRecipientChange.Request(guest) else null
}

private fun List<EventAttendee>.uniqueRecipients(): Map<String, EventAttendee>? {
    val snapshot = toList()
    if (snapshot.size > 100) return null
    val unique = snapshot.distinctBy { it.person.email.lowercase(java.util.Locale.ROOT) }
    return if (unique.size == snapshot.size) snapshot.associateBy { it.person.email } else null
}

// Deliberately bounded to ordinary ASCII mailboxes. Preserve the exact address used by the source.
private val guestLocalPart = Regex("[A-Za-z0-9_+%-]+(?:[.][A-Za-z0-9_+%-]+)*")
private val guestDomainLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

private fun supportedGuestMailbox(address: String): Boolean {
    val local = address.substringBefore('@')
    val domain = address.substringAfter('@')
    return address.length <= 254 && address.count { it == '@' } == 1 && local.length <= 64 && local.matches(guestLocalPart) &&
        '.' in domain && domain.split('.').all { it.matches(guestDomainLabel) }
}
